package com.robotnode.app;

import android.graphics.Bitmap;

import com.robotnode.core.LatestSlot;
import com.robotnode.core.Logs;
import com.robotnode.core.RateMeter;
import com.robotnode.core.YoloPost;

import org.opencv.android.Utils;
import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfByte;
import org.opencv.core.MatOfInt;
import org.opencv.core.Point;
import org.opencv.core.Scalar;
import org.opencv.core.Size;
import org.opencv.imgcodecs.Imgcodecs;
import org.opencv.imgproc.Imgproc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The pipeline thread: paces itself to the target FPS (scaled down when hot), converts the camera
 * frame, runs detection, draws boxes and a status line, and publishes a JPEG for the web page.
 */
final class FrameProcessor extends Thread {
    private static final String TAG = "process";
    private static final Scalar[] PALETTE = {   // BGR, same colours as pixel_node.py
            new Scalar(56, 56, 255), new Scalar(151, 157, 255), new Scalar(31, 112, 255), new Scalar(29, 178, 255),
            new Scalar(49, 210, 207), new Scalar(10, 249, 72), new Scalar(23, 204, 146), new Scalar(134, 219, 61),
            new Scalar(52, 147, 26), new Scalar(187, 212, 0), new Scalar(168, 153, 44), new Scalar(255, 194, 0),
            new Scalar(147, 69, 52), new Scalar(255, 115, 100), new Scalar(236, 24, 0), new Scalar(255, 56, 132),
            new Scalar(133, 0, 82), new Scalar(255, 56, 203), new Scalar(200, 149, 255), new Scalar(199, 55, 255)};

    interface PreviewListener {
        void onPreview(Bitmap bmp);
    }

    /** A detected object for the status JSON (box normalised to 0..1 of the image). */
    static final class Obj {
        final String label;
        final float conf;
        final float[] box;

        Obj(String label, float conf, float[] box) {
            this.label = label;
            this.conf = conf;
            this.box = box;
        }
    }

    private final NodeEngine e;
    final RateMeter rate = new RateMeter();
    final LatestSlot<byte[]> jpegs = new LatestSlot<byte[]>();
    volatile boolean halt;
    volatile double inferenceMs = Double.NaN;
    volatile List<Obj> objects = Collections.emptyList();
    volatile int outW;
    volatile int outH;
    volatile PreviewListener listener;
    private final Mat yuv = new Mat();
    private final Mat bgr = new Mat();
    private final Mat rotated = new Mat();
    private final Mat small = new Mat();
    private final Mat rgba = new Mat();
    private final MatOfByte jpeg = new MatOfByte();
    private final Bitmap[] previews = new Bitmap[3];
    private int previewIndex;

    FrameProcessor(NodeEngine e) {
        super("process");
        this.e = e;
    }

    @Override
    public void run() {
        long lastSeq = 0;
        long nextDue = System.nanoTime();
        while (!halt) {
            try {
                double period = 1.0 / Math.max(0.2, e.targetFps * e.thermal.scale());
                double camRate = e.camera.grabRate.rate();
                double lead = camRate > 0.5 ? Math.min(period, 1.0 / camRate) : 0.0;
                long wait = nextDue - (long) (lead * 1e9) - System.nanoTime();
                if (wait > 0) {
                    Thread.sleep(wait / 1_000_000L, (int) (wait % 1_000_000L));
                }
                e.camera.requestFrame();
                LatestSlot.Entry<CameraController.Frame> f = e.camera.frames.awaitNewer(lastSeq, 1000);
                if (f == null || halt) {
                    continue;
                }
                lastSeq = f.seq;
                long t0 = System.nanoTime();
                process(f.item);
                rate.tick();
                double busy = (System.nanoTime() - t0) / 1e9;
                double duty = Math.max(0.2, Math.min(1.0, e.cfg.maxDuty));
                double idle = busy * (1.0 / duty - 1.0);   // leave the CPU idle part of the time
                if (idle > 0.002) {
                    Thread.sleep((long) (idle * 1000));
                }
                nextDue = Math.max(nextDue + (long) (period * 1e9), System.nanoTime());
            } catch (InterruptedException ie) {
                return;
            } catch (RuntimeException ex) {
                if (Logs.ready("process-err", 10000)) {
                    Logs.e(TAG, "frame failed", ex);
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    private void process(CameraController.Frame fr) {
        if (yuv.rows() != fr.height * 3 / 2 || yuv.cols() != fr.width) {
            yuv.create(fr.height * 3 / 2, fr.width, CvType.CV_8UC1);
        }
        yuv.put(0, 0, fr.nv21);
        Imgproc.cvtColor(yuv, bgr, Imgproc.COLOR_YUV2BGR_NV21);
        Mat img = bgr;
        int rot = NodeEngine.rotationFor(fr.sensorOrientation, fr.front, e.cfg.mount);
        if (rot == 90) {
            Core.rotate(bgr, rotated, Core.ROTATE_90_CLOCKWISE);
            img = rotated;
        } else if (rot == 180) {
            Core.rotate(bgr, rotated, Core.ROTATE_180);
            img = rotated;
        } else if (rot == 270) {
            Core.rotate(bgr, rotated, Core.ROTATE_90_COUNTERCLOCKWISE);
            img = rotated;
        }
        int w = img.cols();
        int h = img.rows();
        List<YoloPost.Det> dets = null;
        Detector det = e.detector;
        if (det != null && e.detectionOn && !e.thermal.critical()) {
            long t0 = System.nanoTime();
            dets = det.detect(img);
            inferenceMs = (System.nanoTime() - t0) / 1e6;
        }
        int sw = e.streamWidth;
        Mat out = img;
        double scale = 1.0;
        if (sw > 0 && w > sw) {
            scale = (double) sw / w;
            Imgproc.resize(img, small, new Size(sw, Math.max(1, Math.round(h * scale))), 0, 0, Imgproc.INTER_AREA);
            out = small;
        }
        List<Obj> objs = new ArrayList<Obj>();
        if (dets != null) {
            for (YoloPost.Det d : dets) {
                String label = det.label(d.cls);
                objs.add(new Obj(label, d.conf, new float[]{d.x1 / w, d.y1 / h, d.x2 / w, d.y2 / h}));
                drawBox(out, d, label, scale);
            }
        }
        objects = objs;
        drawHud(out, hudText(dets));
        outW = out.cols();
        outH = out.rows();
        MatOfInt params = new MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, e.jpegQuality);
        if (Imgcodecs.imencode(".jpg", out, jpeg, params)) {
            jpegs.put(jpeg.toArray());
        }
        params.release();
        PreviewListener l = listener;
        if (l != null) {
            Bitmap bmp = previews[previewIndex];
            if (bmp == null || bmp.getWidth() != out.cols() || bmp.getHeight() != out.rows()) {
                bmp = Bitmap.createBitmap(out.cols(), out.rows(), Bitmap.Config.ARGB_8888);
                previews[previewIndex] = bmp;
            }
            previewIndex = (previewIndex + 1) % previews.length;
            Imgproc.cvtColor(out, rgba, Imgproc.COLOR_BGR2RGBA);
            Utils.matToBitmap(rgba, bmp);
            l.onPreview(bmp);
        }
    }

    private String hudText(List<YoloPost.Det> dets) {
        CameraController c = e.camera;
        int p = c.preset();
        String lens = p >= 0 ? CameraController.NAMES[p] : "camera";
        StringBuilder sb = new StringBuilder(lens).append(' ').append(CameraController.fmt(c.zoom())).append('x');
        if (dets != null) {
            sb.append("  ").append(dets.size()).append(" obj  ").append(String.format(Locale.ROOT, "%.0f ms", inferenceMs));
        } else if (e.thermal.critical()) {
            sb.append("  detection paused: hot");
        } else if (!e.detectionOn) {
            sb.append("  detection off");
        }
        return sb.toString();
    }

    private static void drawBox(Mat img, YoloPost.Det d, String label, double scale) {
        int w = img.cols();
        double fs = Math.min(1.0, Math.max(0.4, w / 1280.0));
        int tk = w < 900 ? 1 : 2;
        int x1 = (int) Math.round(d.x1 * scale);
        int y1 = (int) Math.round(d.y1 * scale);
        int x2 = (int) Math.round(d.x2 * scale);
        int y2 = (int) Math.round(d.y2 * scale);
        Scalar color = PALETTE[d.cls % PALETTE.length];
        Imgproc.rectangle(img, new Point(x1, y1), new Point(x2, y2), color, 2);
        String text = String.format(Locale.ROOT, "%s %.2f", label, d.conf);
        int[] base = new int[1];
        Size ts = Imgproc.getTextSize(text, Imgproc.FONT_HERSHEY_SIMPLEX, fs, tk, base);
        int bh = (int) ts.height + base[0] + 4;
        int top = y1 - bh >= 0 ? y1 - bh : y1;
        Imgproc.rectangle(img, new Point(x1, top), new Point(Math.min(x1 + ts.width + 4, w - 1), top + bh), color, -1);
        double luma = 0.114 * color.val[0] + 0.587 * color.val[1] + 0.299 * color.val[2];
        Scalar ink = luma > 150 ? new Scalar(0, 0, 0) : new Scalar(255, 255, 255);
        Imgproc.putText(img, text, new Point(x1 + 2, top + ts.height + 2), Imgproc.FONT_HERSHEY_SIMPLEX, fs, ink, tk, Imgproc.LINE_AA, false);
    }

    private static void drawHud(Mat img, String text) {
        int h = img.rows();
        double fs = Math.min(0.8, Math.max(0.4, img.cols() / 1280.0));
        int[] base = new int[1];
        Size ts = Imgproc.getTextSize(text, Imgproc.FONT_HERSHEY_SIMPLEX, fs, 1, base);
        Imgproc.rectangle(img, new Point(0, h - ts.height - base[0] - 8), new Point(ts.width + 10, h), new Scalar(0, 0, 0), -1);
        Imgproc.putText(img, text, new Point(5, h - base[0] - 4), Imgproc.FONT_HERSHEY_SIMPLEX, fs, new Scalar(255, 255, 255), 1, Imgproc.LINE_AA, false);
    }

    List<Map<String, Object>> objectsJson() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (Obj o : objects) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("label", o.label);
            m.put("conf", Math.round(o.conf * 1000) / 1000.0);
            m.put("box", new double[]{r3(o.box[0]), r3(o.box[1]), r3(o.box[2]), r3(o.box[3])});
            out.add(m);
        }
        return out;
    }

    private static double r3(float v) {
        return Math.round(v * 1000) / 1000.0;
    }

    void release() {
        yuv.release();
        bgr.release();
        rotated.release();
        small.release();
        rgba.release();
        jpeg.release();
    }
}
