package com.robotnode.app;

import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Size;

import com.robotnode.core.Commands;
import com.robotnode.core.LatestSlot;
import com.robotnode.core.Logs;
import com.robotnode.core.NodeApi;
import com.robotnode.core.OnnxInfo;
import com.robotnode.core.http.HttpServer;
import com.robotnode.core.http.WebApi;
import com.robotnode.core.link.ByteLink;
import com.robotnode.core.link.NetLinks;
import com.robotnode.core.mavlink.FlightApi;
import com.robotnode.core.mavlink.FlightControl;
import com.robotnode.core.mavlink.FlightLink;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/** The running node: camera + detection + web server + flight controller link. */
final class NodeEngine implements NodeApi {
    static final String VERSION = "2.0.0";
    static final String MODEL_ASSET = "yolov8n_320.onnx";
    private static final String TAG = "node";

    final Context ctx;
    final Settings cfg;
    private final Runnable onShutdown;
    private final long started = System.currentTimeMillis();
    private final ConcurrentHashMap<String, byte[]> assetCache = new ConcurrentHashMap<String, byte[]>();
    volatile double targetFps;
    volatile int streamWidth;
    volatile int jpegQuality;
    volatile boolean detectionOn;
    volatile boolean stopping;
    volatile String problem;
    ThermalGovernor thermal;
    CameraController camera;
    Detector detector;
    FrameProcessor processor;
    private HttpServer http;
    private WebApi web;
    private FlightLink flightLink;
    private FlightControl flight;
    private ScheduledExecutorService timer;

    NodeEngine(Context ctx, Settings cfg, Runnable onShutdown) {
        this.ctx = ctx.getApplicationContext();
        this.cfg = cfg;
        this.onShutdown = onShutdown;
        this.targetFps = cfg.fps;
        this.streamWidth = cfg.streamWidth;
        this.jpegQuality = cfg.jpegQuality;
        this.detectionOn = cfg.detection;
    }

    /**
     * OpenCV's JNI library links against the NDK's shared C++ runtime, which ships next to it in the
     * APK (lib/arm64-v8a). Loading the runtime first makes the dependency explicit.
     */
    private static void loadNativeLibraries() {
        try {
            System.loadLibrary("c++_shared");
        } catch (UnsatisfiedLinkError e) {
            Logs.w(TAG, "c++_shared: " + e.getMessage());
        }
        System.loadLibrary("opencv_java4");
    }

    /** Heavy start-up (model load, camera discovery): call off the main thread. */
    void start() throws Exception {
        timer = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "node-timer");
                t.setDaemon(true);
                return t;
            }
        });
        loadNativeLibraries();
        thermal = new ThermalGovernor(ctx);
        thermal.poll();
        try {
            File model = copyModel();
            OnnxInfo info = OnnxInfo.parse(readAll(new java.io.FileInputStream(model)));
            detector = new Detector(model.getAbsolutePath(), MODEL_ASSET, info, cfg.threads, cfg.fp16, cfg.conf, cfg.iou, cfg.maxDet);
            Logs.i(TAG, "Model " + MODEL_ASSET + " " + info.inputHw()[1] + "x" + info.inputHw()[0] + " on " + detector.backendDesc);
        } catch (Throwable t) {
            problem = "Detection unavailable (" + t.getMessage() + "); streaming video only";
            Logs.e(TAG, problem, t);
            detector = null;
        }
        camera = new CameraController(ctx, cfg.captureWidth, cfg.captureHeight);
        String cam = camera.start(cfg.startCamera);
        Logs.i(TAG, cam);
        processor = new FrameProcessor(this);
        processor.start();
        if (!"none".equals(cfg.fcLink)) {
            flightLink = new FlightLink(linkFactory());
            flight = new FlightControl(flightLink);
            flight.setFailsafe(cfg.failsafeAction, cfg.failsafeSeconds);
            flightLink.start();
            flight.start();
            Logs.i(TAG, "Flight controller link: " + linkFactory().describe());
        }
        web = new WebApi(this, 3);
        http = new HttpServer(cfg.port, web, 16);
        IOException last = null;
        for (int i = 0; i < 6; i++) {   // the previous run may still hold the port for a moment
            try {
                http.start();
                last = null;
                break;
            } catch (IOException e) {
                last = e;
                Thread.sleep(500);
            }
        }
        if (last != null) {
            throw new IOException("Port " + cfg.port + " is busy: " + last.getMessage());
        }
        Logs.i(TAG, "Ground station page: http://" + localIp() + ":" + cfg.port + "/");
        timer.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                try {
                    thermal.poll();
                } catch (RuntimeException e) {
                    Logs.w(TAG, "thermal: " + e);
                }
            }
        }, 5, 5, TimeUnit.SECONDS);
    }

    private ByteLink.Factory linkFactory() {
        if ("udp".equals(cfg.fcLink)) {
            return NetLinks.udp(cfg.fcUdpPort, null, 0);
        }
        if ("tcp".equals(cfg.fcLink)) {
            return NetLinks.tcp(cfg.fcHost.trim(), cfg.fcTcpPort);
        }
        return UsbSerialLink.factory(ctx, cfg.fcBaud);
    }

    void stop() {
        stopping = true;
        if (http != null) {
            http.stop();
        }
        if (flight != null) {
            flight.stop();
        }
        if (flightLink != null) {
            flightLink.stop();
        }
        if (timer != null) {
            timer.shutdownNow();
        }
        if (processor != null) {
            processor.halt = true;
            processor.interrupt();
            try {
                processor.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (camera != null) {
            camera.stop();
        }
        if (processor != null) {
            processor.jpegs.wakeAll();
            processor.release();
        }
        if (detector != null) {
            detector.release();
        }
    }

    private File copyModel() throws IOException {
        File out = new File(ctx.getFilesDir(), MODEL_ASSET);
        long updated = 0;
        try {
            updated = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).lastUpdateTime;
        } catch (PackageManager.NameNotFoundException ignored) {
            // can't happen for our own package
        }
        if (out.isFile() && out.length() > 0 && out.lastModified() >= updated) {
            return out;
        }
        InputStream in = ctx.getAssets().open(MODEL_ASSET);
        File tmp = new File(out.getPath() + ".tmp");
        OutputStream os = new FileOutputStream(tmp);
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
        } finally {
            os.close();
            in.close();
        }
        if (!tmp.renameTo(out)) {
            throw new IOException("could not write " + out);
        }
        return out;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
            }
            return bo.toByteArray();
        } finally {
            in.close();
        }
    }

    static int rotationFor(int sensor, boolean front, int mount) {
        return ((sensor + (front ? -mount : mount)) % 360 + 360) % 360;
    }

    // ------------------------------------------------------------------ NodeApi

    @Override
    public String nodeId() {
        return cfg.nodeId;
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public String token() {
        return cfg.token == null ? "" : cfg.token.trim();
    }

    @Override
    public LatestSlot<byte[]> frames() {
        return processor.jpegs;
    }

    @Override
    public FlightControl flight() {
        return flight;
    }

    @Override
    public boolean stopping() {
        return stopping;
    }

    @Override
    public byte[] asset(String path) {
        if (path.contains("..")) {
            return null;
        }
        byte[] b = assetCache.get(path);
        if (b == null) {
            try {
                b = readAll(ctx.getAssets().open(path));
                assetCache.put(path, b);
            } catch (IOException e) {
                return null;
            }
        }
        return b;
    }

    @Override
    public Result execute(String raw, String lease) {
        Commands.Cmd c = Commands.parse(raw);
        if (c.isFlight()) {
            return FlightApi.run(flight, c, lease);
        }
        String a = c.action;
        if (a.equals("switch")) {
            String m = camera.switchTo((int) c.value);
            return new Result(m.startsWith("Lens:") || m.startsWith("Already"), m);
        } else if (a.equals("next")) {
            CameraController.Preset[] ps = camera.presets();
            int cur = Math.max(0, camera.preset());
            for (int i = 1; i <= 4; i++) {
                int n = (cur + i) % 4;
                if (ps[n].available) {
                    String m = camera.switchTo(n);
                    return new Result(m.startsWith("Lens:"), m);
                }
            }
            return new Result(false, "No other camera");
        } else if (a.equals("zoom")) {
            String m = camera.setZoom((float) c.value);
            return new Result(!m.startsWith("Camera not"), m);
        } else if (a.equals("detect") || a.equals("toggle")) {
            if (detector == null) {
                return new Result(false, problem == null ? "Detection unavailable" : problem);
            }
            detectionOn = a.equals("toggle") ? !detectionOn : c.value > 0;
            return new Result(true, detectionOn ? "Detection on" : "Detection paused");
        } else if (a.equals("fps")) {
            if (c.value < 0.5 || c.value > 60) {
                return new Result(false, "FPS must be 0.5-60");
            }
            targetFps = c.value;
            return new Result(true, String.format(Locale.ROOT, "Target %.1f FPS", c.value));
        } else if (a.equals("quality")) {
            if (c.value < 10 || c.value > 100) {
                return new Result(false, "JPEG quality must be 10-100");
            }
            jpegQuality = (int) c.value;
            return new Result(true, "JPEG quality " + jpegQuality);
        } else if (a.equals("conf")) {
            if (c.value < 0.05 || c.value > 0.95 || detector == null) {
                return new Result(false, detector == null ? "Detection unavailable" : "Confidence must be 0.05-0.95");
            }
            detector.conf = (float) c.value;
            return new Result(true, String.format(Locale.ROOT, "Confidence %.2f", c.value));
        } else if (a.equals("status") || a.equals("ping")) {
            return new Result(true, a.equals("ping") ? "pong" : summary());
        } else if (a.equals("shutdown")) {
            if (!cfg.allowRemoteShutdown) {
                return new Result(false, "Remote shutdown is off in the app settings");
            }
            timer.schedule(onShutdown, 500, TimeUnit.MILLISECONDS);
            return new Result(true, "Shutting down");
        }
        return new Result(false, "Unknown command. " + Commands.HELP, 400);
    }

    String summary() {
        int p = camera.preset();
        return String.format(Locale.ROOT, "%s %sx, %.1f FPS, detection %s", p >= 0 ? CameraController.NAMES[p] : "camera",
                CameraController.fmt(camera.zoom()), processor.rate.rate(), detectionOn ? "on" : "off");
    }

    @Override
    public Map<String, Object> status(String lease) {
        Map<String, Object> s = new LinkedHashMap<String, Object>();
        Map<String, Object> node = new LinkedHashMap<String, Object>();
        node.put("id", cfg.nodeId);
        node.put("version", VERSION);
        node.put("ip", localIp());
        node.put("port", cfg.port);
        node.put("uptime_s", (System.currentTimeMillis() - started) / 1000);
        node.put("token_required", !token().isEmpty());
        s.put("node", node);

        Map<String, Object> cam = new LinkedHashMap<String, Object>();
        int p = camera.preset();
        cam.put("state", camera.state());
        cam.put("active", p);
        cam.put("name", p >= 0 ? CameraController.NAMES[p] : "");
        List<Object> presets = new ArrayList<Object>();
        for (int idx : new int[]{CameraController.ULTRAWIDE, CameraController.MAIN, CameraController.TELE, CameraController.FRONT}) {
            CameraController.Preset ps = camera.presets()[idx];
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("index", ps.index);
            m.put("name", CameraController.NAMES[ps.index]);
            m.put("label", ps.label);
            m.put("zoom", Math.round(ps.zoom * 100) / 100.0);
            m.put("available", ps.available);
            m.put("note", ps.note);
            presets.add(m);
        }
        cam.put("presets", presets);
        cam.put("zoom", Math.round(camera.zoom() * 100) / 100.0);
        cam.put("zoom_min", Math.round(camera.zoomMinNow() * 100) / 100.0);
        cam.put("zoom_max", Math.round(camera.zoomMaxNow() * 100) / 100.0);
        cam.put("zoom_kind", camera.logicalZoom() && p != CameraController.FRONT ? "ratio" : "crop");
        cam.put("lens", camera.activeLens());
        Size sz = camera.size();
        cam.put("size", sz == null ? "" : sz.getWidth() + "x" + sz.getHeight());
        cam.put("rotation", rotationFor(camera.sensorOrientation(), camera.isFront(), cfg.mount));
        s.put("camera", cam);

        Map<String, Object> det = new LinkedHashMap<String, Object>();
        det.put("available", detector != null);
        det.put("enabled", detector != null && detectionOn);
        det.put("paused_hot", thermal.critical());
        det.put("model", MODEL_ASSET);
        det.put("backend", detector == null ? "" : detector.backendDesc);
        det.put("conf", detector == null ? 0 : Math.round(detector.conf * 100) / 100.0);
        det.put("inference_ms", round1(processor.inferenceMs));
        det.put("objects", detector != null && detectionOn ? processor.objectsJson() : Collections.emptyList());
        s.put("detection", det);

        Map<String, Object> video = new LinkedHashMap<String, Object>();
        video.put("fps", round1(processor.rate.rate()));
        video.put("target_fps", targetFps);
        video.put("camera_fps", round1(camera.grabRate.rate()));
        video.put("width", processor.outW);
        video.put("height", processor.outH);
        video.put("quality", jpegQuality);
        video.put("viewers", web == null ? 0 : web.viewers());
        s.put("video", video);

        Map<String, Object> sys = new LinkedHashMap<String, Object>();
        sys.put("thermal", thermal.statusName());
        sys.put("temp_c", round1(thermal.batteryTemp()));
        sys.put("throttle", Math.round(thermal.scale() * 100) / 100.0);
        sys.put("battery_pct", thermal.batteryPct());
        sys.put("charging", thermal.charging());
        s.put("system", sys);

        s.put("flight", FlightApi.status(flight, lease));
        s.put("problem", problem);
        return s;
    }

    private static double round1(double v) {
        return Double.isNaN(v) ? Double.NaN : Math.round(v * 10) / 10.0;
    }

    /** Short status for the phone screen and the notification. */
    String flightLine() {
        if (flightLink == null) {
            return "Flight controller: not set up";
        }
        long now = System.currentTimeMillis();
        if (flightLink.vehicle().connected(now)) {
            Map<String, Object> v = flightLink.vehicle().snapshot(now);
            return "Flight controller: " + v.get("autopilot") + " " + v.get("kind") + ", " + v.get("mode")
                    + (Boolean.TRUE.equals(v.get("armed")) ? ", ARMED" : ", disarmed");
        }
        return "Flight controller: " + flightLink.linkStateText();
    }

    String videoLine() {
        return summary() + (detector != null && detectionOn && !Double.isNaN(processor.inferenceMs)
                ? String.format(Locale.ROOT, ", %.0f ms per detection", processor.inferenceMs) : "");
    }

    /** The phone's address on Wi-Fi or its own hotspot (what to type in the browser). */
    static String localIp() {
        String fallback = null;
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                String n = ni.getName();
                for (Enumeration<InetAddress> as = ni.getInetAddresses(); as.hasMoreElements(); ) {
                    InetAddress a = as.nextElement();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) {
                        continue;
                    }
                    if (n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("eth")) {
                        return a.getHostAddress();
                    }
                    if (fallback == null && !n.startsWith("rmnet") && !n.startsWith("ccmni")) {
                        fallback = a.getHostAddress();   // e.g. a VPN such as Tailscale (tun0)
                    }
                }
            }
        } catch (Exception ignored) {
            // no network
        }
        return fallback != null ? fallback : "127.0.0.1";
    }
}
