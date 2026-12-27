package com.robotnode.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * YOLO letterbox geometry and output decoding, matching Ultralytics (and pixel_node.py):
 * YOLOv8/YOLO11 heads [4+nc, N] (or [N, 4+nc]) with class-aware greedy NMS, and NMS-free
 * (YOLOv10/YOLO26 "end2end") heads [K, 6] of x1, y1, x2, y2, score, class.
 */
public final class YoloPost {
    private static final float MAX_WH = 7680f;   // class offset for class-aware NMS (as in Ultralytics)
    private static final int MAX_NMS = 3000;

    private YoloPost() {
    }

    public static final class Det {
        public final int cls;
        public final float conf;
        public final float x1;
        public final float y1;
        public final float x2;
        public final float y2;

        public Det(int cls, float conf, float x1, float y1, float x2, float y2) {
            this.cls = cls;
            this.conf = conf;
            this.x1 = x1;
            this.y1 = y1;
            this.x2 = x2;
            this.y2 = y2;
        }
    }

    /** Aspect-preserving resize + centred padding, identical to Ultralytics' LetterBox. */
    public static final class Letterbox {
        public final double r;
        public final int newW;
        public final int newH;
        public final int top;
        public final int bottom;
        public final int left;
        public final int right;

        public Letterbox(int srcW, int srcH, int dstW, int dstH) {
            r = Math.min((double) dstH / srcH, (double) dstW / srcW);
            newW = (int) Math.rint(srcW * r);   // rint = Python's round-half-even
            newH = (int) Math.rint(srcH * r);
            double dw = (dstW - newW) / 2.0;
            double dh = (dstH - newH) / 2.0;
            top = (int) Math.rint(dh - 0.1);
            bottom = (int) Math.rint(dh + 0.1);
            left = (int) Math.rint(dw - 0.1);
            right = (int) Math.rint(dw + 0.1);
        }
    }

    /**
     * @param out     raw output, flattened
     * @param dims    output dimensions (leading 1s are ignored)
     * @param allowed per-class filter, or null for all classes
     */
    public static List<Det> decode(float[] out, int[] dims, boolean end2end, float confThres, float iouThres, int maxDet,
                                   boolean[] allowed, Letterbox lb, int srcW, int srcH) {
        int[] d = squeeze(dims);
        List<Det> dets = new ArrayList<Det>();
        if (d.length != 2 || d[0] == 0 || d[1] == 0) {
            return dets;
        }
        int rows = d[0];
        int cols = d[1];
        if (end2end || (cols == 6 && rows > 6)) {
            for (int i = 0; i < rows; i++) {
                int o = i * cols;
                float s = out[o + 4];
                int c = (int) out[o + 5];
                if (s >= confThres && (allowed == null || (c >= 0 && c < allowed.length && allowed[c]))) {
                    dets.add(new Det(c, s, out[o], out[o + 1], out[o + 2], out[o + 3]));
                }
            }
            sortStable(dets);
        } else {
            // standard head: channels x anchors (transpose view if given anchors x channels)
            boolean transposed = rows > cols;
            int channels = transposed ? cols : rows;
            int anchors = transposed ? rows : cols;
            int nc = channels - 4;
            if (nc <= 0) {
                return dets;
            }
            List<Det> cand = new ArrayList<Det>();
            for (int a = 0; a < anchors; a++) {
                int best = 0;
                float bestScore = -Float.MAX_VALUE;
                for (int c = 0; c < nc; c++) {
                    float s = transposed ? out[a * channels + 4 + c] : out[(4 + c) * anchors + a];
                    if (s > bestScore) {   // first maximum wins, like numpy argmax
                        bestScore = s;
                        best = c;
                    }
                }
                if (bestScore < confThres || (allowed != null && (best >= allowed.length || !allowed[best]))) {
                    continue;
                }
                float cx = transposed ? out[a * channels] : out[a];
                float cy = transposed ? out[a * channels + 1] : out[anchors + a];
                float w = transposed ? out[a * channels + 2] : out[2 * anchors + a];
                float h = transposed ? out[a * channels + 3] : out[3 * anchors + a];
                cand.add(new Det(best, bestScore, cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2));
            }
            if (cand.size() > MAX_NMS) {
                sortStable(cand);
                cand = new ArrayList<Det>(cand.subList(0, MAX_NMS));
            }
            dets = nms(cand, iouThres);
        }
        if (dets.size() > maxDet) {
            dets = new ArrayList<Det>(dets.subList(0, maxDet));
        }
        // undo the letterbox: model input pixels -> source pixels, clipped to the frame
        List<Det> outList = new ArrayList<Det>(dets.size());
        for (Det x : dets) {
            outList.add(new Det(x.cls, x.conf,
                    clip((float) ((x.x1 - lb.left) / lb.r), srcW), clip((float) ((x.y1 - lb.top) / lb.r), srcH),
                    clip((float) ((x.x2 - lb.left) / lb.r), srcW), clip((float) ((x.y2 - lb.top) / lb.r), srcH)));
        }
        return outList;
    }

    private static float clip(float v, int max) {
        return Math.max(0f, Math.min(max, v));
    }

    private static int[] squeeze(int[] dims) {
        int i = 0;
        while (dims.length - i > 2 && dims[i] == 1) {
            i++;
        }
        return Arrays.copyOfRange(dims, i, dims.length);
    }

    private static void sortStable(List<Det> l) {
        java.util.Collections.sort(l, new Comparator<Det>() {   // Collections.sort is stable
            @Override
            public int compare(Det a, Det b) {
                return Float.compare(b.conf, a.conf);
            }
        });
    }

    /** Greedy class-aware NMS (same semantics as torchvision.ops.nms with class offsets). */
    static List<Det> nms(List<Det> cand, float iouThres) {
        List<Det> order = new ArrayList<Det>(cand);
        sortStable(order);
        int n = order.size();
        float[] x1 = new float[n];
        float[] y1 = new float[n];
        float[] x2 = new float[n];
        float[] y2 = new float[n];
        float[] area = new float[n];
        for (int i = 0; i < n; i++) {
            Det d = order.get(i);
            float off = d.cls * MAX_WH;
            x1[i] = d.x1 + off;
            y1[i] = d.y1 + off;
            x2[i] = d.x2 + off;
            y2[i] = d.y2 + off;
            area[i] = Math.max(0f, x2[i] - x1[i]) * Math.max(0f, y2[i] - y1[i]);
        }
        boolean[] removed = new boolean[n];
        List<Det> keep = new ArrayList<Det>();
        for (int i = 0; i < n; i++) {
            if (removed[i]) {
                continue;
            }
            keep.add(order.get(i));
            for (int j = i + 1; j < n; j++) {
                if (removed[j]) {
                    continue;
                }
                float iw = Math.max(0f, Math.min(x2[i], x2[j]) - Math.max(x1[i], x1[j]));
                float ih = Math.max(0f, Math.min(y2[i], y2[j]) - Math.max(y1[i], y1[j]));
                float inter = iw * ih;
                float iou = inter / (area[i] + area[j] - inter + 1e-9f);
                if (iou > iouThres) {
                    removed[j] = true;
                }
            }
        }
        return keep;
    }
}
