package com.robotnode.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Unit tests for the plain-Java core.
 * Usage: CoreTest FIXTURE_DIR MODEL.onnx   (fixtures from tests/python/gen_yolo_fixtures.py)
 */
public final class CoreTest {
    private static final List<String> FAILED = new ArrayList<String>();
    private static int total;

    static void check(String name, boolean ok, Object detail) {
        total++;
        if (!ok) {
            FAILED.add(name);
        }
        System.out.println((ok ? "PASS " : "FAIL ") + name + (ok || detail == null ? "" : " -- " + detail));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> obj(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object o) {
        return (List<Object>) o;
    }

    static double d(Object o) {
        return ((Number) o).doubleValue();
    }

    static float[] readFloats(File f) throws Exception {
        byte[] b = Files.readAllBytes(f.toPath());
        float[] out = new float[b.length / 4];
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out);
        return out;
    }

    static double iou(double[] a, double[] b) {
        double iw = Math.max(0, Math.min(a[2], b[2]) - Math.max(a[0], b[0]));
        double ih = Math.max(0, Math.min(a[3], b[3]) - Math.max(a[1], b[1]));
        double inter = iw * ih;
        return inter / ((a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter);
    }

    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        Map<String, Object> fx = obj(MiniJson.parse(new String(Files.readAllBytes(new File(dir, "cases.json").toPath()), "UTF-8")));

        // ---- YOLO decoding vs pixel_node.py and Ultralytics
        for (Object co : list(fx.get("cases"))) {
            Map<String, Object> c = obj(co);
            String name = (String) c.get("name");
            List<Object> dl = list(c.get("dims"));
            int[] dims = new int[dl.size()];
            for (int i = 0; i < dims.length; i++) {
                dims[i] = (int) d(dl.get(i));
            }
            int srcW = (int) d(list(c.get("src")).get(0));
            int srcH = (int) d(list(c.get("src")).get(1));
            int dstW = (int) d(list(c.get("dst")).get(0));
            int dstH = (int) d(list(c.get("dst")).get(1));
            YoloPost.Letterbox lb = new YoloPost.Letterbox(srcW, srcH, dstW, dstH);
            check(name + ": letterbox matches Python", Math.abs(lb.r - d(c.get("r"))) < 1e-12
                    && lb.left == (int) d(list(c.get("pad")).get(0)) && lb.top == (int) d(list(c.get("pad")).get(1)), lb.r + " " + lb.left + " " + lb.top);
            float[] raw = readFloats(new File(dir, name + ".bin"));
            List<YoloPost.Det> dets = YoloPost.decode(raw, dims, false, 0.25f, 0.45f, 300, null, lb, srcW, srcH);
            List<Object> py = list(c.get("python"));
            boolean same = dets.size() == py.size();
            double maxBox = 0;
            double maxConf = 0;
            for (int i = 0; same && i < dets.size(); i++) {
                List<Object> p = list(py.get(i));
                YoloPost.Det x = dets.get(i);
                same = x.cls == (int) d(p.get(0));
                maxConf = Math.max(maxConf, Math.abs(x.conf - d(p.get(1))));
                double[] b = {x.x1, x.y1, x.x2, x.y2};
                for (int k = 0; k < 4; k++) {
                    maxBox = Math.max(maxBox, Math.abs(b[k] - d(p.get(2 + k))));
                }
            }
            check(name + ": decode == pixel_node.py (" + py.size() + " dets)", same && maxBox < 1e-2 && maxConf < 1e-6,
                    "java " + dets.size() + " maxBox " + maxBox + " maxConf " + maxConf);
            if (c.containsKey("ultralytics")) {
                List<Object> ul = list(c.get("ultralytics"));
                boolean match = ul.size() == dets.size();
                double worst = 1;
                for (int i = 0; match && i < ul.size(); i++) {
                    List<Object> u = list(ul.get(i));
                    YoloPost.Det x = dets.get(i);
                    double[] ub = {d(u.get(2)), d(u.get(3)), d(u.get(4)), d(u.get(5))};
                    worst = Math.min(worst, iou(ub, new double[]{x.x1, x.y1, x.x2, x.y2}));
                    match = x.cls == (int) d(u.get(0)) && Math.abs(x.conf - d(u.get(1))) < 2e-3;
                }
                check(name + ": decode == Ultralytics (IoU >= 0.99)", match && worst >= 0.99, "worst IoU " + worst);
            }
            boolean[] onlyPerson = new boolean[80];
            onlyPerson[0] = true;
            List<YoloPost.Det> persons = YoloPost.decode(raw, dims, false, 0.25f, 0.45f, 300, onlyPerson, lb, srcW, srcH);
            boolean allPersons = true;
            for (YoloPost.Det x : persons) {
                allPersons &= x.cls == 0;
            }
            check(name + ": class filter", allPersons && !persons.isEmpty(), persons.size());
        }
        // NMS-free head: rows of x1, y1, x2, y2, score, class
        float[] e2e = {10, 10, 50, 50, 0.9f, 2, 12, 12, 52, 52, 0.8f, 2, 0, 0, 5, 5, 0.1f, 1, 100, 100, 200, 300, 0.95f, 0};
        YoloPost.Letterbox same = new YoloPost.Letterbox(320, 320, 320, 320);
        List<YoloPost.Det> ed = YoloPost.decode(e2e, new int[]{1, 4, 6}, true, 0.25f, 0.45f, 10, null, same, 320, 320);
        check("end2end head: no NMS, sorted, thresholded, clipped", ed.size() == 3 && ed.get(0).cls == 0 && ed.get(0).y2 == 300
                && ed.get(1).conf == 0.9f && ed.get(2).conf == 0.8f, ed.size());

        // ---- letterbox geometry for awkward sizes
        for (Object go : list(fx.get("letterbox"))) {
            Map<String, Object> g = obj(go);
            int w = (int) d(list(g.get("src")).get(0));
            int h = (int) d(list(g.get("src")).get(1));
            int dw = (int) d(list(g.get("dst")).get(0));
            int dh = (int) d(list(g.get("dst")).get(1));
            YoloPost.Letterbox lb = new YoloPost.Letterbox(w, h, dw, dh);
            int outH = lb.newH + lb.top + lb.bottom;
            int outW = lb.newW + lb.left + lb.right;
            check("letterbox " + w + "x" + h + " -> " + dw + "x" + dh, Math.abs(lb.r - d(g.get("r"))) < 1e-12
                    && lb.left == (int) d(g.get("left")) && lb.top == (int) d(g.get("top"))
                    && outH == (int) d(list(g.get("shape")).get(0)) && outW == (int) d(list(g.get("shape")).get(1)),
                    lb.r + " " + lb.left + " " + lb.top + " " + outW + "x" + outH);
        }

        // ---- ONNX header
        byte[] model;
        InputStream in = new FileInputStream(args[1]);
        try {
            model = new byte[(int) new File(args[1]).length()];
            int off = 0;
            while (off < model.length) {
                off += in.read(model, off, model.length - off);
            }
        } finally {
            in.close();
        }
        OnnxInfo info = OnnxInfo.parse(model);
        Map<String, Object> want = obj(fx.get("onnx"));
        List<Object> shape = list(want.get("shape"));
        boolean shapeOk = info.inputShape != null && info.inputShape.length == shape.size();
        for (int i = 0; shapeOk && i < shape.size(); i++) {
            shapeOk = info.inputShape[i] == (int) d(shape.get(i));
        }
        String[] names = info.names();
        check("onnx: input shape", shapeOk, java.util.Arrays.toString(info.inputShape));
        check("onnx: input size", info.inputHw()[0] == 320 && info.inputHw()[1] == 320, java.util.Arrays.toString(info.inputHw()));
        check("onnx: class names", names.length == (int) d(want.get("names")) && names[0].equals(want.get("first_name"))
                && names[names.length - 1].equals(want.get("last_name")), names.length + " " + names[0]);
        check("onnx: end2end flag", info.end2end() == Boolean.TRUE.equals(want.get("end2end")), info.end2end());
        check("onnx: garbage input is harmless", OnnxInfo.parse(new byte[]{1, 2, 3, (byte) 0xff}).names().length == 80, null);

        // ---- commands
        String[][] cmds = {
                {"SWITCH_CAM_3", "switch 3.0"}, {"switch cam 2", "switch 2.0"}, {"lens tele", "switch 3.0"}, {"TELEPHOTO", "switch 3.0"},
                {"ultrawide", "switch 2.0"}, {"front", "switch 1.0"}, {"main", "switch 0.0"}, {"set zoom 2.5x", "zoom 2.5"},
                {"ZOOM_5", "zoom 5.0"}, {"pause detection", "detect 0.0"}, {"RESUME", "detect 1.0"}, {"SET_FPS_12", "fps 12.0"},
                {"set conf 45", "conf 0.45"}, {"SET_QUALITY_80", "quality 80.0"}, {"next cam", "next"},
                {"arm", "arm"}, {"DISARM", "disarm"}, {"takeoff", "takeoff"}, {"take off 12m", "takeoff 12.0"}, {"TAKEOFF_2.5", "takeoff 2.5"},
                {"land", "land"}, {"rtl", "rtl"}, {"return home", "rtl"}, {"hold", "hold"}, {"stop", "hold"},
                {"mode loiter", "mode LOITER"}, {"SET_MODE_ALT_HOLD", "mode ALT_HOLD"}, {"mode auto.loiter", "mode AUTO.LOITER"},
                {"kill", "kill 0.0"}, {"KILL_CONFIRM", "kill 1.0"}, {"emergency stop confirm", "kill 1.0"},
                {"failsafe rtl 8", "failsafe 8.0 RTL"}, {"FAILSAFE_NONE", "failsafe NONE"}, {"fc reconnect", "fc_reconnect"},
                {"status", "status"}, {"shutdown", "shutdown"}, {"bogus thing", "unknown BOGUS_THING"},
        };
        for (String[] c : cmds) {
            String got = Commands.parse(c[0]).toString();
            check("command '" + c[0] + "'", got.equals(c[1]), got);
        }
        check("flight commands flagged", Commands.parse("ARM").isFlight() && Commands.parse("mode loiter").isFlight()
                && !Commands.parse("SWITCH_CAM_1").isFlight(), null);

        // ---- JSON writer
        Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
        m.put("s", "a\"b\\c\n</script>\u0001");
        m.put("nan", Double.NaN);
        m.put("int", 3.0);
        m.put("f", 2.5f);
        m.put("arr", new int[]{1, 2});
        m.put("l", java.util.Arrays.asList(true, null, 7L));
        String js = Json.write(m);
        check("json writer", js.equals("{\"s\":\"a\\\"b\\\\c\\n\\u003c/script>\\u0001\",\"nan\":null,\"int\":3,\"f\":2.5,\"arr\":[1,2],\"l\":[true,null,7]}"), js);
        Object back = MiniJson.parse(js);
        check("json round trip", "a\"b\\c\n</script>\u0001".equals(obj(back).get("s")), back);

        // ---- small utilities
        RateMeter rm = new RateMeter(1.0);
        for (int i = 0; i < 20; i++) {
            rm.tick();
            Thread.sleep(10);
        }
        check("rate meter", rm.rate() > 20, rm.rate());
        final LatestSlot<String> slot = new LatestSlot<String>();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ignored) {
                    return;
                }
                slot.put("x");
            }
        }).start();
        LatestSlot.Entry<String> e = slot.awaitNewer(0, 2000);
        check("latest slot wakes waiters", e != null && "x".equals(e.item) && e.seq == 1, e);
        check("latest slot times out", slot.awaitNewer(1, 50) == null, null);

        System.out.println("RESULT: " + (total - FAILED.size()) + "/" + total + " passed" + (FAILED.isEmpty() ? "" : "; FAILED: " + FAILED));
        System.exit(FAILED.isEmpty() ? 0 : 1);
    }
}
