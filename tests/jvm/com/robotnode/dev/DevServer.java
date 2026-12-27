package com.robotnode.dev;

import com.robotnode.core.Commands;
import com.robotnode.core.Json;
import com.robotnode.core.LatestSlot;
import com.robotnode.core.NodeApi;
import com.robotnode.core.http.HttpServer;
import com.robotnode.core.http.WebApi;
import com.robotnode.core.link.ByteLink;
import com.robotnode.core.link.NetLinks;
import com.robotnode.core.mavlink.FlightApi;
import com.robotnode.core.mavlink.FlightControl;
import com.robotnode.core.mavlink.FlightLink;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs the phone's web ground station on a PC, with recorded camera frames and a real MAVLink link
 * (e.g. ArduPilot SITL). For trying the page and for the browser tests; see docs/simulator.md.
 *
 *   java -cp CLASSES com.robotnode.dev.DevServer --assets android/assets [--port 8765]
 *        [--fc tcp:127.0.0.1:5760 | udp:14550] [--frames DIR_WITH_JPEGS] [--token SECRET]
 */
public final class DevServer implements NodeApi {
    private final File assets;
    private final String token;
    private final LatestSlot<byte[]> frames = new LatestSlot<byte[]>();
    private final FlightControl flight;
    private final long started = System.currentTimeMillis();
    private volatile boolean stopping;
    // simulated camera state
    private volatile int active = 0;
    private volatile double zoom = 1.0;
    private volatile boolean detection = true;
    private volatile double fps = 15;
    private volatile double conf = 0.35;
    private volatile int quality = 70;
    private WebApi api;
    private int port;

    DevServer(File assets, String token, FlightControl flight) {
        this.assets = assets;
        this.token = token;
        this.flight = flight;
    }

    @Override
    public String nodeId() {
        return "dev-pc";
    }

    @Override
    public String version() {
        return "dev";
    }

    @Override
    public String token() {
        return token;
    }

    private static Map<String, Object> preset(int index, String name, String label, double zoom) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("index", index);
        m.put("name", name);
        m.put("label", label);
        m.put("zoom", zoom);
        m.put("available", true);
        return m;
    }

    @Override
    public Map<String, Object> status(String lease) {
        Map<String, Object> s = new LinkedHashMap<String, Object>();
        Map<String, Object> node = new LinkedHashMap<String, Object>();
        node.put("id", nodeId());
        node.put("version", version());
        node.put("ip", "127.0.0.1");
        node.put("port", port);
        node.put("uptime_s", (System.currentTimeMillis() - started) / 1000);
        node.put("token_required", !token.isEmpty());
        s.put("node", node);
        Map<String, Object> cam = new LinkedHashMap<String, Object>();
        cam.put("state", "running");
        cam.put("active", active);
        String[] names = {"main", "front", "ultrawide", "telephoto"};
        cam.put("name", names[active]);
        cam.put("presets", Arrays.asList(preset(2, "ultrawide", "0.5x", 0.5), preset(0, "main", "1x", 1),
                preset(3, "telephoto", "5x", 5), preset(1, "front", "Front", 1)));
        cam.put("zoom", zoom);
        cam.put("zoom_min", active == 1 ? 1 : 0.5);
        cam.put("zoom_max", active == 1 ? 4 : 20);
        cam.put("zoom_kind", "ratio");
        cam.put("lens", zoom >= 5 ? "telephoto 19 mm (id 4)" : zoom < 0.95 ? "ultrawide 2.2 mm (id 3)" : active == 1 ? "front" : "main 6.8 mm (id 2)");
        cam.put("size", "1280x720");
        cam.put("rotation", 0);
        s.put("camera", cam);
        Map<String, Object> det = new LinkedHashMap<String, Object>();
        det.put("available", true);
        det.put("enabled", detection);
        det.put("model", "yolov8n_320.onnx");
        det.put("backend", "simulated");
        det.put("conf", conf);
        det.put("inference_ms", 38.5);
        List<Object> objs = new ArrayList<Object>();
        if (detection) {
            objs.add(obj("person", 0.87, 0.06, 0.25, 0.33, 0.95));
            objs.add(obj("person", 0.81, 0.30, 0.28, 0.48, 0.92));
            objs.add(obj("bus", 0.79, 0.02, 0.24, 0.98, 0.80));
        }
        det.put("objects", objs);
        s.put("detection", det);
        Map<String, Object> video = new LinkedHashMap<String, Object>();
        video.put("fps", fps);
        video.put("target_fps", fps);
        video.put("camera_fps", 30);
        video.put("width", 640);
        video.put("height", 360);
        video.put("quality", quality);
        video.put("viewers", api == null ? 0 : api.viewers());
        s.put("video", video);
        Map<String, Object> sys = new LinkedHashMap<String, Object>();
        sys.put("thermal", "none");
        sys.put("temp_c", 33.5);
        sys.put("throttle", 1.0);
        sys.put("battery_pct", 81);
        sys.put("charging", false);
        s.put("system", sys);
        s.put("flight", FlightApi.status(flight, lease));
        s.put("problem", null);
        return s;
    }

    private static Map<String, Object> obj(String label, double c, double x1, double y1, double x2, double y2) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("label", label);
        m.put("conf", c);
        m.put("box", new double[]{x1, y1, x2, y2});
        return m;
    }

    @Override
    public Result execute(String raw, String lease) {
        Commands.Cmd c = Commands.parse(raw);
        if (c.isFlight()) {
            return FlightApi.run(flight, c, lease);
        }
        if (c.action.equals("switch")) {
            int i = (int) c.value;
            if (i < 0 || i > 3) {
                return new Result(false, "No camera " + i);
            }
            active = i;
            zoom = i == 2 ? 0.5 : i == 3 ? 5 : 1;
            return new Result(true, "Camera " + i);
        } else if (c.action.equals("zoom")) {
            zoom = Math.max(0.5, Math.min(20, c.value));
            return new Result(true, "Zoom " + zoom + "x");
        } else if (c.action.equals("detect")) {
            detection = c.value > 0;
            return new Result(true, detection ? "Detection on" : "Detection paused");
        } else if (c.action.equals("toggle")) {
            detection = !detection;
            return new Result(true, detection ? "Detection on" : "Detection paused");
        } else if (c.action.equals("fps")) {
            fps = Math.max(1, Math.min(30, c.value));
            return new Result(true, "Target " + fps + " FPS");
        } else if (c.action.equals("conf")) {
            conf = c.value;
            return new Result(true, "Confidence " + conf);
        } else if (c.action.equals("quality")) {
            quality = (int) c.value;
            return new Result(true, "JPEG quality " + quality);
        } else if (c.action.equals("status") || c.action.equals("ping")) {
            return new Result(true, "pong");
        }
        return new Result(false, "Unknown command. " + Commands.HELP, 400);
    }

    @Override
    public LatestSlot<byte[]> frames() {
        return frames;
    }

    @Override
    public FlightControl flight() {
        return flight;
    }

    @Override
    public byte[] asset(String path) {
        File f = new File(assets, path);
        try {
            return f.isFile() ? Files.readAllBytes(f.toPath()) : null;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public boolean stopping() {
        return stopping;
    }

    public static void main(String[] args) throws Exception {
        String assets = "android/assets";
        int port = 8765;
        String fc = "";
        String framesDir = null;
        String token = "";
        for (int i = 0; i < args.length - 1; i += 2) {
            if (args[i].equals("--assets")) {
                assets = args[i + 1];
            } else if (args[i].equals("--port")) {
                port = Integer.parseInt(args[i + 1]);
            } else if (args[i].equals("--fc")) {
                fc = args[i + 1];
            } else if (args[i].equals("--frames")) {
                framesDir = args[i + 1];
            } else if (args[i].equals("--token")) {
                token = args[i + 1];
            }
        }
        FlightControl control = null;
        if (!fc.isEmpty()) {
            String[] p = fc.split(":");
            ByteLink.Factory f = p[0].equals("udp") ? NetLinks.udp(Integer.parseInt(p[1]), null, 0)
                    : NetLinks.tcp(p[1], Integer.parseInt(p[2]));
            FlightLink link = new FlightLink(f);
            link.start();
            control = new FlightControl(link);
            control.start();
        }
        final DevServer node = new DevServer(new File(assets), token, control);
        node.api = new WebApi(node, 3);
        HttpServer http = new HttpServer(port, node.api, 16);
        http.start();
        node.port = http.port();
        System.out.println("Web ground station: http://127.0.0.1:" + node.port + "/" + (token.isEmpty() ? "" : "?token=" + token));
        final List<byte[]> jpegs = new ArrayList<byte[]>();
        if (framesDir != null) {
            File[] files = new File(framesDir).listFiles();
            if (files != null) {
                Arrays.sort(files);
                for (File f : files) {
                    if (f.getName().toLowerCase().endsWith(".jpg")) {
                        jpegs.add(Files.readAllBytes(f.toPath()));
                    }
                }
            }
        }
        long i = 0;
        while (true) {
            if (!jpegs.isEmpty()) {
                node.frames.put(jpegs.get((int) (i++ % jpegs.size())));
            }
            Thread.sleep((long) (1000 / node.fps));
            if (i < 0) {
                System.out.println(Json.write(node.status(null)));
            }
        }
    }
}
