package com.robotnode.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;

import com.robotnode.core.LatestSlot;
import com.robotnode.core.Logs;
import com.robotnode.core.RateMeter;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Camera2 capture with four lens presets: 0 main, 1 front, 2 ultrawide, 3 telephoto.
 *
 * <p>Android 11+ phones with a "logical" back camera (Pixel and most current phones): one camera,
 * and the zoom ratio picks the physical lens (ultrawide below 1x, telephoto at its native ratio).
 * Switching between back lenses only changes the zoom, so it is instant.
 *
 * <p>Android 10, or phones that expose each lens as its own camera (often Huawei/Honor): every back
 * camera the phone lets apps open becomes a preset, switching reopens the camera, and zoom is a
 * digital crop of the current lens. Lenses the phone hides from apps are shown as unavailable.
 */
final class CameraController {
    private static final String TAG = "camera";
    static final int MAIN = 0;
    static final int FRONT = 1;
    static final int ULTRAWIDE = 2;
    static final int TELE = 3;
    static final String[] NAMES = {"main", "front", "ultrawide", "telephoto"};

    static final class Frame {
        final byte[] nv21;
        final int width;
        final int height;
        final long timeNs;
        final boolean front;
        final int sensorOrientation;

        Frame(byte[] nv21, int width, int height, long timeNs, boolean front, int sensorOrientation) {
            this.nv21 = nv21;
            this.width = width;
            this.height = height;
            this.timeNs = timeNs;
            this.front = front;
            this.sensorOrientation = sensorOrientation;
        }
    }

    static final class Preset {
        final int index;
        String cameraId;
        float zoom = 1f;
        String label;
        boolean available;
        String note = "";

        Preset(int index) {
            this.index = index;
            this.label = index == FRONT ? "Front" : NAMES[index];
        }
    }

    /** A physical lens behind the logical camera (for "lens in use"). */
    static final class Lens {
        final String id;
        final float focalMm;
        final String role;

        Lens(String id, float focalMm, String role) {
            this.id = id;
            this.focalMm = focalMm;
            this.role = role;
        }
    }

    private final Context ctx;
    private final CameraManager mgr;
    private final int wantW;
    private final int wantH;
    private final HandlerThread thread = new HandlerThread("camera");
    private final Handler handler;
    private final Executor executor;
    final LatestSlot<Frame> frames = new LatestSlot<Frame>();
    final RateMeter grabRate = new RateMeter();
    private final Preset[] presets = new Preset[4];
    private final List<Lens> lenses = new ArrayList<Lens>();
    private boolean logicalZoom;
    private float zoomMin = 1f;
    private float zoomMax = 1f;

    // state (camera thread unless noted)
    private volatile int preset = -1;
    private volatile float zoom = 1f;
    private volatile String state = "stopped";
    private volatile String activePhysical;
    private volatile Size size;
    private volatile int sensorOrientation;
    private volatile boolean front;
    private volatile boolean running;
    private volatile boolean want;
    private String openId;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private CameraCharacteristics chars;
    private int generation;
    private long backoffMs = 1000;
    private final byte[][] buffers = new byte[2][];
    private int bufIndex;

    CameraController(Context ctx, int wantW, int wantH) throws CameraAccessException {
        this.ctx = ctx.getApplicationContext();
        this.mgr = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        this.wantW = wantW;
        this.wantH = wantH;
        thread.start();
        handler = new Handler(thread.getLooper());
        executor = new Executor() {
            @Override
            public void execute(Runnable r) {
                handler.post(r);
            }
        };
        for (int i = 0; i < 4; i++) {
            presets[i] = new Preset(i);
        }
        discover();
    }

    // ------------------------------------------------------------------ discovery

    private static float activeWidthMm(CameraCharacteristics c) {
        SizeF phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        Size pixels = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        Rect active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (phys == null || pixels == null || active == null || pixels.getWidth() <= 0) {
            return -1f;
        }
        return phys.getWidth() * active.width() / (float) pixels.getWidth();
    }

    private static float focal(CameraCharacteristics c) {
        float[] f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        return f != null && f.length > 0 ? f[0] : Float.NaN;
    }

    /** focal length / sensor width: proportional to how "zoomed in" a lens is. */
    private static float metric(CameraCharacteristics c) {
        float w = activeWidthMm(c);
        float f = focal(c);
        return w > 0 && !Float.isNaN(f) ? f / w : -1f;
    }

    private static boolean has(int[] caps, int cap) {
        if (caps != null) {
            for (int c : caps) {
                if (c == cap) {
                    return true;
                }
            }
        }
        return false;
    }

    private void discover() throws CameraAccessException {
        List<String> back = new ArrayList<String>();
        String frontId = null;
        for (String id : mgr.getCameraIdList()) {
            CameraCharacteristics c = mgr.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            if (facing == null) {
                continue;
            }
            if (facing == CameraMetadata.LENS_FACING_BACK) {
                back.add(id);
            } else if (facing == CameraMetadata.LENS_FACING_FRONT && frontId == null) {
                frontId = id;
            }
        }
        Collections.sort(back, new java.util.Comparator<String>() {
            @Override
            public int compare(String a, String b) {   // "0" first, then numerically
                try {
                    return Integer.valueOf(a).compareTo(Integer.valueOf(b));
                } catch (NumberFormatException e) {
                    return a.compareTo(b);
                }
            }
        });
        if (frontId != null) {
            presets[FRONT].cameraId = frontId;
            presets[FRONT].available = true;
        }
        if (back.isEmpty()) {
            Logs.w(TAG, "no back camera");
            return;
        }

        // Android 11+: a logical back camera whose zoom ratio switches lenses
        String logical = null;
        Range<Float> range = null;
        if (Build.VERSION.SDK_INT >= 30) {
            for (String id : back) {
                CameraCharacteristics c = mgr.getCameraCharacteristics(id);
                Range<Float> r = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
                if (r != null && r.getUpper() > 1.01f && has(caps, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) {
                    logical = id;
                    range = r;
                    break;
                }
            }
        }
        if (logical != null) {
            discoverLogical(logical, range);
        } else {
            discoverSeparate(back);
        }
        StringBuilder sb = new StringBuilder("Lenses: ");
        for (Preset p : presets) {
            sb.append(NAMES[p.index]).append('=').append(p.available ? p.cameraId + "@" + fmt(p.zoom) + "x" : "n/a").append(' ');
        }
        Logs.i(TAG, sb.toString() + (logicalZoom ? "(logical zoom " + fmt(zoomMin) + "-" + fmt(zoomMax) + "x)" : "(separate cameras)"));
    }

    private void discoverLogical(String id, Range<Float> range) throws CameraAccessException {
        logicalZoom = true;
        zoomMin = range.getLower();
        zoomMax = range.getUpper();
        CameraCharacteristics c = mgr.getCameraCharacteristics(id);
        float logicalWidth = activeWidthMm(c);
        float[] lf = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        // per physical lens: {focal, metric, width}
        List<String> ids = new ArrayList<String>();
        List<float[]> optics = new ArrayList<float[]>();
        if (Build.VERSION.SDK_INT >= 28) {
            for (String pid : c.getPhysicalCameraIds()) {
                try {
                    CameraCharacteristics pc = mgr.getCameraCharacteristics(pid);
                    ids.add(pid);
                    optics.add(new float[]{focal(pc), metric(pc), activeWidthMm(pc)});
                } catch (IllegalArgumentException e) {
                    Logs.w(TAG, "physical camera " + pid + ": " + e.getMessage());
                }
            }
        }
        float ref = referenceMetric(metric(c), logicalWidth, lf != null ? lf.length : 0, optics);
        float teleEq = Float.NaN;
        for (int i = 0; i < ids.size(); i++) {
            float m = optics.get(i)[1];
            float eq = ref > 0 && m > 0 ? m / ref : Float.NaN;
            String role = Float.isNaN(eq) ? "lens" : eq < 0.85f ? "ultrawide" : eq > 1.8f ? "telephoto" : "main";
            lenses.add(new Lens(ids.get(i), optics.get(i)[0], role));
            if ("telephoto".equals(role) && (Float.isNaN(teleEq) || eq > teleEq)) {
                teleEq = eq;
            }
        }
        presets[MAIN].cameraId = id;
        presets[MAIN].zoom = 1f;
        presets[MAIN].label = "1x";
        presets[MAIN].available = true;
        if (zoomMin < 0.95f) {
            presets[ULTRAWIDE].cameraId = id;
            presets[ULTRAWIDE].zoom = zoomMin;
            presets[ULTRAWIDE].label = fmt(zoomMin) + "x";
            presets[ULTRAWIDE].available = true;
        }
        float tz = Float.NaN;
        if (!Float.isNaN(teleEq)) {
            tz = Math.min(teleSwitchZoom(teleEq), zoomMax);
        } else if (lenses.isEmpty() && zoomMax >= 5f) {
            tz = 5f;   // no lens metadata: most phones with this much zoom have a ~5x telephoto
            presets[TELE].note = "lens not confirmed by the phone";
        }
        if (!Float.isNaN(tz)) {
            presets[TELE].cameraId = id;
            presets[TELE].zoom = tz;
            presets[TELE].label = fmt(tz) + "x";
            presets[TELE].available = true;
        }
    }

    private void discoverSeparate(List<String> back) throws CameraAccessException {
        logicalZoom = false;
        String main = back.get(0);
        float mainM = metric(mgr.getCameraCharacteristics(main));
        String uw = null;
        String tele = null;
        float uwM = Float.MAX_VALUE;
        float teleM = 0;
        for (String id : back) {
            if (id.equals(main)) {
                continue;
            }
            CameraCharacteristics c = mgr.getCameraCharacteristics(id);
            int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            if (!has(caps, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) {
                continue;   // depth-only and similar sensors
            }
            float m = metric(c);
            if (m <= 0 || mainM <= 0) {
                continue;
            }
            if (m < mainM * 0.85f && m < uwM) {
                uw = id;
                uwM = m;
            } else if (m > mainM * 1.8f && m > teleM) {
                tele = id;
                teleM = m;
            }
        }
        presets[MAIN].cameraId = main;
        presets[MAIN].label = "1x";
        presets[MAIN].available = true;
        if (uw != null) {
            presets[ULTRAWIDE].cameraId = uw;
            presets[ULTRAWIDE].label = fmt(uwM / mainM) + "x";
            presets[ULTRAWIDE].zoom = uwM / mainM;
            presets[ULTRAWIDE].available = true;
        } else {
            presets[ULTRAWIDE].label = "Wide";
            presets[ULTRAWIDE].note = "this phone doesn't let apps open its ultrawide lens";
        }
        if (tele != null) {
            presets[TELE].cameraId = tele;
            presets[TELE].label = fmt(teleM / mainM) + "x";
            presets[TELE].zoom = teleM / mainM;
            presets[TELE].available = true;
        } else {
            presets[TELE].label = "Tele";
            presets[TELE].note = "this phone doesn't let apps open its telephoto lens";
        }
    }

    /** See core tests: the logical camera's 1x lens is the one whose sensor matches the logical sensor. */
    static float referenceMetric(float logicalMetric, float logicalWidthMm, int logicalFocalCount, List<float[]> lenses) {
        if (logicalFocalCount <= 1 || logicalWidthMm <= 0) {
            return logicalMetric;
        }
        float best = Float.NaN;
        float bestDiff = 0.1f;
        for (float[] l : lenses) {
            if (l[1] > 0 && l[2] > 0) {
                float diff = Math.abs(l[2] - logicalWidthMm) / logicalWidthMm;
                if (diff <= bestDiff) {
                    bestDiff = diff;
                    best = l[1];
                }
            }
        }
        return Float.isNaN(best) ? logicalMetric : best;
    }

    /** Zoom for the telephoto preset: HALs switch at the lens' native ratio, marketed as a whole number. */
    static float teleSwitchZoom(float teleEq) {
        return Math.max(teleEq * 1.02f, (float) Math.ceil(teleEq - 0.3f));
    }

    static String fmt(float v) {
        String s = String.format(Locale.ROOT, v < 1 ? "%.2f" : "%.1f", v);
        if (s.contains(".")) {
            s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        }
        return s;
    }

    // ------------------------------------------------------------------ open / switch

    /** Starts with a preset (falls back to main). Blocks until the camera opens or fails (max ~10 s). */
    String start(int index) {
        running = true;
        if (index < 0 || index > 3 || !presets[index].available) {
            index = MAIN;
        }
        return openBlocking(index);
    }

    /** Switches lens preset; returns a message. */
    String switchTo(int index) {
        if (index < 0 || index > 3) {
            return "No camera " + index + " (0 main, 1 front, 2 ultrawide, 3 telephoto)";
        }
        Preset p = presets[index];
        if (!p.available) {
            return "No " + NAMES[index] + " lens: " + (p.note.isEmpty() ? "not found" : p.note);
        }
        if (index == preset && Math.abs(zoom - p.zoom) < 0.01f) {
            return "Already on " + NAMES[index];
        }
        if (p.cameraId.equals(openId) && device != null) {
            final float z = logicalZoom ? p.zoom : 1f;
            preset = index;
            postZoom(z);
            return "Lens: " + NAMES[index] + " (" + p.label + ")";
        }
        int previous = preset;
        String r = openBlocking(index);
        if (r.startsWith("Lens:")) {
            return r;
        }
        if (previous >= 0 && previous != index) {
            openBlocking(previous);
        }
        return r;
    }

    /** Zoom (logical: ratio that may change lens; separate cameras: digital crop of the current lens). */
    String setZoom(float z) {
        if (preset < 0) {
            return "Camera not running";
        }
        float min = zoomMinNow();
        float max = zoomMaxNow();
        z = Math.max(min, Math.min(max, z));
        if (logicalZoom && preset != FRONT) {
            preset = presetForZoom(z);
        }
        postZoom(z);
        return "Zoom " + fmt(z) + "x";
    }

    float zoomMinNow() {
        if (logicalZoom && preset != FRONT) {
            return zoomMin;
        }
        return 1f;
    }

    float zoomMaxNow() {
        if (logicalZoom && preset != FRONT) {
            return zoomMax;
        }
        CameraCharacteristics c = chars;
        if (c == null) {
            return 1f;
        }
        if (Build.VERSION.SDK_INT >= 30) {
            Range<Float> r = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            if (r != null) {
                return r.getUpper();
            }
        }
        Float d = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
        return d == null ? 1f : d;
    }

    private int presetForZoom(float z) {
        if (presets[TELE].available && z >= presets[TELE].zoom * 0.98f) {
            return TELE;
        }
        if (presets[ULTRAWIDE].available && z < 0.95f) {
            return ULTRAWIDE;
        }
        return MAIN;
    }

    private void postZoom(final float z) {
        zoom = z;
        handler.post(new Runnable() {
            @Override
            public void run() {
                repeat();
            }
        });
    }

    private String openBlocking(final int index) {
        final CountDownLatch done = new CountDownLatch(1);
        final String[] result = {"Camera did not open"};
        handler.post(new Runnable() {
            @Override
            public void run() {
                openOnThread(index, new Callback() {
                    @Override
                    public void done(String message) {
                        result[0] = message;
                        done.countDown();
                    }
                });
            }
        });
        try {
            if (!done.await(10, TimeUnit.SECONDS)) {
                return "Camera did not open in 10 s";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return result[0];
    }

    private interface Callback {
        void done(String message);
    }

    private void closeOnThread() {
        if (session != null) {
            try {
                session.close();
            } catch (RuntimeException ignored) {
                // already closed
            }
            session = null;
        }
        if (device != null) {
            device.close();
            device = null;
        }
        if (reader != null) {
            reader.close();
            reader = null;
        }
        openId = null;
    }

    @SuppressLint("MissingPermission")
    private void openOnThread(final int index, final Callback cb) {
        final int gen = ++generation;
        closeOnThread();
        final Preset p = presets[index];
        try {
            chars = mgr.getCameraCharacteristics(p.cameraId);
        } catch (CameraAccessException | IllegalArgumentException e) {
            cb.done("Camera " + p.cameraId + ": " + e.getMessage());
            return;
        }
        Integer so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
        sensorOrientation = so == null ? 0 : so;
        front = facing != null && facing == CameraMetadata.LENS_FACING_FRONT;
        final Size s = chooseSize(chars);
        size = s;
        reader = ImageReader.newInstance(s.getWidth(), s.getHeight(), ImageFormat.YUV_420_888, 3);
        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override
            public void onImageAvailable(ImageReader r) {
                onImage(r);
            }
        }, handler);
        state = "opening " + NAMES[index];
        final boolean[] reported = {false};
        try {
            mgr.openCamera(p.cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice cam) {
                    if (gen != generation) {
                        cam.close();
                        if (!reported[0]) {
                            reported[0] = true;
                            cb.done("superseded");
                        }
                        return;
                    }
                    device = cam;
                    openId = p.cameraId;
                    preset = index;
                    zoom = logicalZoom && index != FRONT ? p.zoom : 1f;
                    createSession(gen, cb, reported);
                }

                @Override
                public void onDisconnected(CameraDevice cam) {
                    cam.close();
                    failure(gen, "disconnected (another app took the camera?)", cb, reported);
                }

                @Override
                public void onError(CameraDevice cam, int error) {
                    cam.close();
                    failure(gen, errorName(error), cb, reported);
                }
            }, handler);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
            failure(gen, e.getMessage(), cb, reported);
        }
    }

    private void createSession(final int gen, final Callback cb, final boolean[] reported) {
        List<OutputConfiguration> outs = new ArrayList<OutputConfiguration>();
        outs.add(new OutputConfiguration(reader.getSurface()));
        SessionConfiguration sc = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, executor,
                new CameraCaptureSession.StateCallback() {
                    @Override
                    public void onConfigured(CameraCaptureSession s) {
                        if (gen != generation) {
                            s.close();
                            return;
                        }
                        session = s;
                        state = "running";
                        backoffMs = 1000;
                        repeat();
                        if (!reported[0]) {
                            reported[0] = true;
                            Preset p = presets[preset];
                            cb.done("Lens: " + NAMES[preset] + " (" + p.label + ")");
                        }
                    }

                    @Override
                    public void onConfigureFailed(CameraCaptureSession s) {
                        failure(gen, "capture session failed", cb, reported);
                    }
                });
        try {
            device.createCaptureSession(sc);
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException e) {
            failure(gen, e.getMessage(), cb, reported);
        }
    }

    private void failure(int gen, String why, Callback cb, boolean[] reported) {
        if (gen != generation) {
            return;
        }
        Logs.w(TAG, "camera: " + why);
        state = "error: " + why;
        closeOnThread();
        if (!reported[0]) {
            reported[0] = true;
            cb.done("Camera failed: " + why);
        }
        final int idx = preset < 0 ? MAIN : preset;
        if (running) {   // keep trying (e.g. another app had the camera)
            final long wait = backoffMs;
            backoffMs = Math.min(backoffMs * 2, 10000);
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (running && device == null) {
                        openOnThread(idx, new Callback() {
                            @Override
                            public void done(String message) {
                                // background retry: nothing to report
                            }
                        });
                    }
                }
            }, wait);
        }
    }

    private Size chooseSize(CameraCharacteristics c) {
        StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
        if (sizes == null || sizes.length == 0) {
            return new Size(wantW, wantH);
        }
        double wantAspect = (double) wantW / wantH;
        Size best = null;
        double bestScore = Double.MAX_VALUE;
        for (Size s : sizes) {
            double aspect = (double) s.getWidth() / s.getHeight();
            double areaRatio = (double) s.getWidth() * s.getHeight() / ((double) wantW * wantH);
            // prefer the same shape, then the closest size (a bit smaller beats much bigger)
            double score = Math.abs(aspect - wantAspect) * 4 + Math.abs(Math.log(areaRatio)) + (areaRatio > 1 ? 0.3 : 0);
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best;
    }

    /** (Re)issues the repeating request with the current zoom. Camera thread. */
    private void repeat() {
        if (device == null || session == null || chars == null) {
            return;
        }
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(reader.getSurface());
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON);
            int[] af = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            if (has(af, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            } else if (has(af, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            }
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            Range<Integer> fps = fpsRange(chars);
            if (fps != null) {
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
            }
            applyZoom(b, zoom);
            session.setRepeatingRequest(b.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult res) {
                    if (Build.VERSION.SDK_INT >= 29) {
                        String id = res.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
                        if (id != null) {
                            activePhysical = id;
                        }
                    }
                }
            }, handler);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Logs.w(TAG, "repeating request: " + e.getMessage());
        }
    }

    private void applyZoom(CaptureRequest.Builder b, float z) {
        if (Build.VERSION.SDK_INT >= 30 && chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, z);
            return;
        }
        Rect active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (active == null || z <= 1.001f) {
            return;
        }
        int w = Math.round(active.width() / z);
        int h = Math.round(active.height() / z);
        int x = active.left + (active.width() - w) / 2;
        int y = active.top + (active.height() - h) / 2;
        b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(x, y, x + w, y + h));
    }

    private static Range<Integer> fpsRange(CameraCharacteristics c) {
        Range<Integer>[] ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null) {
            return null;
        }
        Range<Integer> best = null;
        for (Range<Integer> r : ranges) {   // up to 30 fps, lower bound as close to 15 as possible
            if (r.getUpper() > 30) {
                continue;
            }
            if (best == null || r.getUpper() > best.getUpper()
                    || (r.getUpper().equals(best.getUpper()) && Math.abs(r.getLower() - 15) < Math.abs(best.getLower() - 15))) {
                best = r;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ frames

    /** The processor asks for a frame; only then is the next image copied (saves memory bandwidth). */
    void requestFrame() {
        want = true;
    }

    private void onImage(ImageReader r) {
        Image img;
        try {
            img = r.acquireLatestImage();
        } catch (IllegalStateException e) {
            return;
        }
        if (img == null) {
            return;
        }
        try {
            grabRate.tick();
            if (!want) {
                return;
            }
            want = false;
            int w = img.getWidth();
            int h = img.getHeight();
            int need = w * h * 3 / 2;
            byte[] buf = buffers[bufIndex];
            if (buf == null || buf.length != need) {
                buf = new byte[need];
                buffers[bufIndex] = buf;
            }
            bufIndex ^= 1;
            copyNv21(img, buf);
            Integer ts = chars == null ? null : chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
            long t = ts != null && ts == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME ? img.getTimestamp() : SystemClock.elapsedRealtimeNanos();
            frames.put(new Frame(buf, w, h, t, front, sensorOrientation));
        } finally {
            img.close();
        }
    }

    /** YUV_420_888 (any strides) -> NV21. */
    static void copyNv21(Image img, byte[] out) {
        int w = img.getWidth();
        int h = img.getHeight();
        Image.Plane[] planes = img.getPlanes();
        ByteBuffer y = planes[0].getBuffer();
        int yRow = planes[0].getRowStride();
        int yPix = planes[0].getPixelStride();
        int pos = 0;
        if (yPix == 1 && yRow == w) {
            y.get(out, 0, w * h);
            pos = w * h;
        } else {
            byte[] row = new byte[yRow];
            for (int r = 0; r < h; r++) {
                y.position(r * yRow);
                int len = Math.min(yRow, y.remaining());
                y.get(row, 0, len);
                if (yPix == 1) {
                    System.arraycopy(row, 0, out, pos, w);
                    pos += w;
                } else {
                    for (int c = 0; c < w; c++) {
                        out[pos++] = row[c * yPix];
                    }
                }
            }
        }
        ByteBuffer u = planes[1].getBuffer();
        ByteBuffer v = planes[2].getBuffer();
        int uvRow = planes[1].getRowStride();
        int uvPix = planes[1].getPixelStride();
        int cw = w / 2;
        int ch = h / 2;
        for (int r = 0; r < ch; r++) {
            int base = r * uvRow;
            for (int c = 0; c < cw; c++) {
                int i = base + c * uvPix;
                out[pos++] = v.get(i);
                out[pos++] = u.get(i);
            }
        }
    }

    // ------------------------------------------------------------------ status

    void stop() {
        running = false;
        final CountDownLatch done = new CountDownLatch(1);
        handler.post(new Runnable() {
            @Override
            public void run() {
                generation++;
                closeOnThread();
                state = "stopped";
                done.countDown();
            }
        });
        try {
            done.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        thread.quitSafely();
        frames.wakeAll();
    }

    static String errorName(int e) {
        switch (e) {
            case CameraDevice.StateCallback.ERROR_CAMERA_IN_USE:
                return "camera in use by another app";
            case CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE:
                return "too many cameras open";
            case CameraDevice.StateCallback.ERROR_CAMERA_DISABLED:
                return "camera disabled by policy";
            case CameraDevice.StateCallback.ERROR_CAMERA_DEVICE:
                return "camera device error";
            case CameraDevice.StateCallback.ERROR_CAMERA_SERVICE:
                return "camera service error";
            default:
                return "camera error " + e;
        }
    }

    Preset[] presets() {
        return presets;
    }

    int preset() {
        return preset;
    }

    float zoom() {
        return zoom;
    }

    boolean logicalZoom() {
        return logicalZoom;
    }

    String state() {
        return state;
    }

    Size size() {
        return size;
    }

    boolean isFront() {
        return front;
    }

    int sensorOrientation() {
        return sensorOrientation;
    }

    /** e.g. "telephoto 18.9 mm (id 4)" for the physical lens the phone is using right now. */
    String activeLens() {
        int p = preset;
        if (p < 0) {
            return "";
        }
        String id = activePhysical;
        if (logicalZoom && p != FRONT && id != null) {
            for (Lens l : lenses) {
                if (l.id.equals(id)) {
                    return l.role + (Float.isNaN(l.focalMm) ? "" : " " + fmt(l.focalMm) + " mm") + " (id " + id + ")";
                }
            }
            return "id " + id;
        }
        CameraCharacteristics c = chars;
        float f = c == null ? Float.NaN : focal(c);
        return NAMES[p] + (Float.isNaN(f) ? "" : " " + fmt(f) + " mm") + " (camera " + presets[p].cameraId + ")";
    }
}
