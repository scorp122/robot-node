package com.robotnode.core.mavlink;

import com.robotnode.core.Json;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Test helper driven by tests/python/test_mavlink.py, which checks this app's MAVLink code against
 * pymavlink.
 *   decode  - stdin: hex byte stream; stdout: JSON with packets, parser stats and the Vehicle snapshot
 *   encode  - stdout: JSON list of frames built by MavMsg/MavCodec (v2 and v1)
 *   modes   - stdout: JSON of the mode tables and stick mappings
 */
public final class MavlinkCli {
    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "decode";
        if (mode.equals("decode")) {
            decode();
        } else if (mode.equals("encode")) {
            encode();
        } else if (mode.equals("modes")) {
            modes();
        }
    }

    private static void decode() throws Exception {
        BufferedReader r = new BufferedReader(new InputStreamReader(System.in, "US-ASCII"));
        StringBuilder hex = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) {
            hex.append(line.trim());
        }
        byte[] data = new byte[hex.length() / 2];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        final List<Object> packets = new ArrayList<Object>();
        final Vehicle v = new Vehicle();
        final long now = 1_000_000L;
        MavCodec.Parser p = new MavCodec.Parser();
        MavCodec.Parser.Listener l = new MavCodec.Parser.Listener() {
            @Override
            public void onPacket(MavCodec.Packet pk) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("id", pk.msgId);
                m.put("sys", pk.sysId);
                m.put("comp", pk.compId);
                m.put("seq", pk.seq);
                m.put("v2", pk.v2);
                packets.add(m);
                v.update(pk, now);
            }
        };
        // feed in awkward chunk sizes to exercise frame reassembly
        int[] chunks = {1, 7, 3, 64, 2, 300, 5};
        int off = 0;
        int ci = 0;
        while (off < data.length) {
            int n = Math.min(chunks[ci++ % chunks.length], data.length - off);
            p.feed(data, off, n, l);
            off += n;
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("packets", packets);
        Map<String, Object> st = new LinkedHashMap<String, Object>();
        st.put("packets", p.packets);
        st.put("crc_errors", p.crcErrors);
        st.put("unknown", p.unknown);
        st.put("dropped", p.droppedBytes);
        out.put("stats", st);
        out.put("snapshot", v.snapshot(now));
        out.put("ack400", v.lastAckResult(400));
        System.out.println(Json.write(out));
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append(String.format("%02x", x & 0xff));
        }
        return sb.toString();
    }

    private static void encode() {
        List<Object> out = new ArrayList<Object>();
        for (int v1 = 0; v1 <= 1; v1++) {
            MavCodec.Encoder e = new MavCodec.Encoder(255, 190);
            e.setV1(v1 == 1);
            String ver = v1 == 1 ? "v1" : "v2";
            add(out, ver, "heartbeat", e.frame(MavMsg.HEARTBEAT, MavMsg.heartbeat(6, 8, 0, 0, 4)));
            add(out, ver, "arm", e.frame(MavMsg.COMMAND_LONG, MavMsg.commandLong(1, 1, 400, 0, 1f, 0f)));
            add(out, ver, "kill", e.frame(MavMsg.COMMAND_LONG, MavMsg.commandLong(1, 1, 400, 2, 0f, MavMsg.FORCE_DISARM_MAGIC)));
            add(out, ver, "takeoff", e.frame(MavMsg.COMMAND_LONG, MavMsg.commandLong(1, 1, 22, 1, 0, 0, 0, Float.NaN, Float.NaN, Float.NaN, 5f)));
            add(out, ver, "mode", e.frame(MavMsg.COMMAND_LONG, MavMsg.commandLong(1, 1, 176, 0, 1f, 5f)));
            add(out, ver, "interval", e.frame(MavMsg.COMMAND_LONG, MavMsg.commandLong(1, 1, 511, 0, 30f, 200000f)));
            add(out, ver, "manual", e.frame(MavMsg.MANUAL_CONTROL, MavMsg.manualControl(1, 500, -1000, 750, -3, 0)));
            add(out, ver, "manual_release", e.frame(MavMsg.MANUAL_CONTROL, MavMsg.manualControl(1, 32767, 32767, 32767, 32767, 0)));
            add(out, ver, "manual_zero", e.frame(MavMsg.MANUAL_CONTROL, MavMsg.manualControl(1, 0, 0, 0, 0, 0)));
            add(out, ver, "streams", e.frame(MavMsg.REQUEST_DATA_STREAM, MavMsg.requestDataStream(1, 1, 0, 4, true)));
            add(out, ver, "set_mode", e.frame(MavMsg.SET_MODE, MavMsg.setMode(1, 1, 6)));
            add(out, ver, "param_read", e.frame(MavMsg.PARAM_REQUEST_READ, MavMsg.paramRequestRead(1, 1, "MAV_GCS_SYSID")));
            add(out, ver, "param_set", e.frame(MavMsg.PARAM_SET, MavMsg.paramSet(1, 1, "FS_GCS_ENABLE", 1f, 2)));
        }
        System.out.println(Json.write(out));
    }

    private static void add(List<Object> out, String ver, String name, byte[] frame) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ver", ver);
        m.put("name", name);
        m.put("hex", hex(frame));
        out.add(m);
    }

    private static void modes() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("copter", MavModes.COPTER);
        out.put("plane", MavModes.PLANE);
        out.put("rover", MavModes.ROVER);
        out.put("sub", MavModes.SUB);
        Map<String, Object> px4 = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, Integer> e : MavModes.PX4.entrySet()) {
            px4.put(e.getKey(), e.getValue() & 0xffffffffL);
        }
        out.put("px4", px4);
        Map<String, Object> kinds = new LinkedHashMap<String, Object>();
        for (int t = 0; t < 45; t++) {
            kinds.put(String.valueOf(t), MavModes.kind(t).label);
        }
        out.put("kinds", kinds);
        Map<String, Object> sticks = new LinkedHashMap<String, Object>();
        sticks.put("copter_fwd", MavModes.manualControl(MavModes.profile(3, 2), 0.5f, 0, 0, 0));
        sticks.put("copter_up", MavModes.manualControl(MavModes.profile(3, 2), 0, 0, 1f, 0));
        sticks.put("copter_neutral", MavModes.manualControl(MavModes.profile(3, 2), 0, 0, 0, 0));
        sticks.put("rover_fwd_right", MavModes.manualControl(MavModes.profile(3, 10), 0.5f, 0.25f, 0, 0));
        sticks.put("rover_yaw", MavModes.manualControl(MavModes.profile(3, 10), 0, 0.1f, 0, -0.8f));
        out.put("sticks", sticks);
        System.out.println(Json.write(out));
    }
}
