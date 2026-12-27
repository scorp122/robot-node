package com.robotnode.core;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads what the app needs from an .onnx file without an ONNX library: Ultralytics' metadata
 * (class names, imgsz, end2end) and the first input's shape (-1 for dynamic dimensions).
 */
public final class OnnxInfo {
    public static final String[] COCO80 = {
            "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
            "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat", "dog",
            "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack", "umbrella",
            "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball", "kite",
            "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket", "bottle",
            "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich",
            "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch",
            "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse", "remote",
            "keyboard", "cell phone", "microwave", "oven", "toaster", "sink", "refrigerator", "book",
            "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush",
    };
    private static final Charset UTF8 = Charset.forName("UTF-8");

    public final Map<String, String> meta = new LinkedHashMap<String, String>();
    public int[] inputShape;   // null if not found

    private OnnxInfo() {
    }

    /** Never throws: a file it can't read just yields empty metadata. */
    public static OnnxInfo parse(byte[] buf) {
        OnnxInfo info = new OnnxInfo();
        try {
            info.read(buf);
        } catch (RuntimeException e) {
            Logs.w("onnx", "could not read ONNX header: " + e);
        }
        return info;
    }

    private static final class Cursor {
        final byte[] b;
        int pos;
        final int end;

        Cursor(byte[] b, int start, int end) {
            this.b = b;
            this.pos = start;
            this.end = end;
        }

        long varint() {
            long result = 0;
            int shift = 0;
            while (true) {
                if (pos >= end) {
                    throw new IllegalArgumentException("truncated varint");
                }
                int x = b[pos++] & 0xff;
                result |= (long) (x & 0x7f) << shift;
                if (x < 0x80) {
                    return result;
                }
                shift += 7;
                if (shift > 70) {
                    throw new IllegalArgumentException("malformed varint");
                }
            }
        }

        /** Next field: {number, wireType, value-or-start, end} (end used for length-delimited). */
        long[] next() {
            long key = varint();
            int num = (int) (key >>> 3);
            int wire = (int) (key & 7);
            switch (wire) {
                case 0:
                    return new long[]{num, 0, varint(), 0};
                case 2: {
                    long len = varint();
                    if (pos + len > end) {
                        throw new IllegalArgumentException("truncated field");
                    }
                    long s = pos;
                    pos += (int) len;
                    return new long[]{num, 2, s, s + len};
                }
                case 1:
                    pos += 8;
                    return new long[]{num, 1, 0, 0};
                case 5:
                    pos += 4;
                    return new long[]{num, 5, 0, 0};
                default:
                    throw new IllegalArgumentException("unsupported wire type " + wire);
            }
        }

        boolean more() {
            return pos < end;
        }
    }

    private static long[] first(byte[] b, long start, long end, int field) {
        Cursor c = new Cursor(b, (int) start, (int) end);
        while (c.more()) {
            long[] f = c.next();
            if (f[0] == field && f[1] == 2) {
                return f;
            }
        }
        return null;
    }

    private void read(byte[] b) {
        Cursor c = new Cursor(b, 0, b.length);
        while (c.more()) {
            long[] f = c.next();
            if (f[1] != 2) {
                continue;
            }
            if (f[0] == 14) {   // ModelProto.metadata_props: StringStringEntryProto {key = 1, value = 2}
                Cursor kv = new Cursor(b, (int) f[2], (int) f[3]);
                String k = null;
                String v = "";
                while (kv.more()) {
                    long[] e = kv.next();
                    if (e[1] == 2) {
                        String s = new String(b, (int) e[2], (int) (e[3] - e[2]), UTF8);
                        if (e[0] == 1) {
                            k = s;
                        } else if (e[0] == 2) {
                            v = s;
                        }
                    }
                }
                if (k != null && !k.isEmpty()) {
                    meta.put(k, v);
                }
            } else if (f[0] == 7 && inputShape == null) {   // graph -> input(11) -> type(2) -> tensor_type(1) -> shape(2)
                long[] vi = first(b, f[2], f[3], 11);
                long[] t = vi == null ? null : first(b, vi[2], vi[3], 2);
                t = t == null ? null : first(b, t[2], t[3], 1);
                long[] s = t == null ? null : first(b, t[2], t[3], 2);
                if (s != null) {
                    List<Integer> dims = new ArrayList<Integer>();
                    Cursor dc = new Cursor(b, (int) s[2], (int) s[3]);
                    while (dc.more()) {
                        long[] d = dc.next();
                        if (d[0] == 1 && d[1] == 2) {   // TensorShapeProto.dim
                            int dim = -1;
                            Cursor x = new Cursor(b, (int) d[2], (int) d[3]);
                            while (x.more()) {
                                long[] e = x.next();
                                if (e[0] == 1 && e[1] == 0 && e[2] > 0) {   // dim_value (dim_param -> dynamic)
                                    dim = (int) e[2];
                                }
                            }
                            dims.add(dim);
                        }
                    }
                    inputShape = new int[dims.size()];
                    for (int i = 0; i < inputShape.length; i++) {
                        inputShape[i] = dims.get(i);
                    }
                }
            }
        }
    }

    public boolean end2end() {
        String v = meta.get("end2end");
        return v != null && v.trim().equalsIgnoreCase("true");
    }

    /** Square input size from metadata ("[320, 320]" or "320"), or 0. */
    public int metaImgsz() {
        String v = meta.get("imgsz");
        if (v == null) {
            return 0;
        }
        Matcher m = Pattern.compile("\\d+").matcher(v);
        return m.find() ? Integer.parseInt(m.group()) : 0;
    }

    /** Model input height/width: fixed shape if present, else metadata, rounded up to a multiple of 32. */
    public int[] inputHw() {
        if (inputShape != null && inputShape.length == 4 && inputShape[2] > 0 && inputShape[3] > 0) {
            return new int[]{inputShape[2], inputShape[3]};
        }
        int s = metaImgsz();
        s = s > 0 ? s : 640;
        s = (s + 31) / 32 * 32;
        return new int[]{s, s};
    }

    /** Class names from Ultralytics' Python-dict metadata, falling back to COCO. */
    public String[] names() {
        String raw = meta.get("names");
        if (raw != null) {
            Matcher m = Pattern.compile("(\\d+)\\s*:\\s*(?:'((?:[^'\\\\]|\\\\.)*)'|\"((?:[^\"\\\\]|\\\\.)*)\")").matcher(raw);
            Map<Integer, String> byId = new LinkedHashMap<Integer, String>();
            int max = -1;
            while (m.find()) {
                int id = Integer.parseInt(m.group(1));
                String name = m.group(2) != null ? m.group(2) : m.group(3);
                byId.put(id, name.replace("\\'", "'").replace("\\\"", "\""));
                max = Math.max(max, id);
            }
            if (max >= 0 && byId.size() == max + 1) {
                String[] out = new String[max + 1];
                for (Map.Entry<Integer, String> e : byId.entrySet()) {
                    out[e.getKey()] = e.getValue();
                }
                return out;
            }
        }
        return COCO80.clone();
    }
}
