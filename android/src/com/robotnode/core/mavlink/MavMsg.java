package com.robotnode.core.mavlink;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;

/**
 * The MAVLink messages this app sends and reads: ids, CRC extras, wire lengths, payload builders and
 * field readers. Layouts follow the MAVLink "common"/"ardupilotmega" definitions (fields sorted by
 * size, extensions last) and are checked against pymavlink by the tests.
 */
public final class MavMsg {
    private MavMsg() {
    }

    // message ids
    public static final int HEARTBEAT = 0;
    public static final int SYS_STATUS = 1;
    public static final int SYSTEM_TIME = 2;
    public static final int SET_MODE = 11;
    public static final int PARAM_REQUEST_READ = 20;
    public static final int PARAM_VALUE = 22;
    public static final int PARAM_SET = 23;
    public static final int GPS_RAW_INT = 24;
    public static final int ATTITUDE = 30;
    public static final int GLOBAL_POSITION_INT = 33;
    public static final int RC_CHANNELS = 65;
    public static final int REQUEST_DATA_STREAM = 66;
    public static final int MANUAL_CONTROL = 69;
    public static final int VFR_HUD = 74;
    public static final int COMMAND_LONG = 76;
    public static final int COMMAND_ACK = 77;
    public static final int BATTERY_STATUS = 147;
    public static final int AUTOPILOT_VERSION = 148;
    public static final int HOME_POSITION = 242;
    public static final int EXTENDED_SYS_STATE = 245;
    public static final int STATUSTEXT = 253;

    // {id, crc_extra, full length (with extensions), base length (MAVLink 1)}
    private static final int[][] TABLE = {
            {HEARTBEAT, 50, 9, 9},
            {SYS_STATUS, 124, 43, 31},
            {SYSTEM_TIME, 137, 12, 12},
            {SET_MODE, 89, 6, 6},
            {PARAM_REQUEST_READ, 214, 20, 20},
            {PARAM_VALUE, 220, 25, 25},
            {PARAM_SET, 168, 23, 23},
            {GPS_RAW_INT, 24, 52, 30},
            {ATTITUDE, 39, 28, 28},
            {GLOBAL_POSITION_INT, 104, 28, 28},
            {RC_CHANNELS, 118, 42, 42},
            {REQUEST_DATA_STREAM, 148, 6, 6},
            {MANUAL_CONTROL, 243, 30, 11},
            {VFR_HUD, 20, 20, 20},
            {COMMAND_LONG, 152, 33, 33},
            {COMMAND_ACK, 143, 10, 3},
            {BATTERY_STATUS, 154, 54, 36},
            {AUTOPILOT_VERSION, 178, 78, 60},
            {HOME_POSITION, 104, 60, 52},
            {EXTENDED_SYS_STATE, 130, 2, 2},
            {STATUSTEXT, 83, 54, 51},
    };
    private static final int[] CRC_EXTRA = new int[256];
    private static final int[] FULL_LEN = new int[256];
    private static final int[] BASE_LEN = new int[256];

    static {
        java.util.Arrays.fill(CRC_EXTRA, -1);
        for (int[] row : TABLE) {
            CRC_EXTRA[row[0]] = row[1];
            FULL_LEN[row[0]] = row[2];
            BASE_LEN[row[0]] = row[3];
        }
    }

    /** CRC extra byte, or -1 for messages this app does not handle. */
    public static int crcExtra(int msgId) {
        return msgId >= 0 && msgId < 256 ? CRC_EXTRA[msgId] : -1;
    }

    public static int fullLength(int msgId) {
        return msgId >= 0 && msgId < 256 ? FULL_LEN[msgId] : 0;
    }

    public static int baseLength(int msgId) {
        return msgId >= 0 && msgId < 256 ? BASE_LEN[msgId] : 0;
    }

    // enums used by the app
    public static final int MAV_TYPE_GCS = 6;
    public static final int MAV_AUTOPILOT_GENERIC = 0;
    public static final int MAV_AUTOPILOT_ARDUPILOTMEGA = 3;
    public static final int MAV_AUTOPILOT_INVALID = 8;
    public static final int MAV_AUTOPILOT_PX4 = 12;
    public static final int MAV_MODE_FLAG_CUSTOM_MODE_ENABLED = 1;
    public static final int MAV_MODE_FLAG_SAFETY_ARMED = 128;
    public static final int MAV_STATE_ACTIVE = 4;

    public static final int MAV_CMD_NAV_RETURN_TO_LAUNCH = 20;
    public static final int MAV_CMD_NAV_LAND = 21;
    public static final int MAV_CMD_NAV_TAKEOFF = 22;
    public static final int MAV_CMD_DO_SET_MODE = 176;
    public static final int MAV_CMD_COMPONENT_ARM_DISARM = 400;
    public static final int MAV_CMD_SET_MESSAGE_INTERVAL = 511;
    public static final int MAV_CMD_REQUEST_MESSAGE = 512;
    /** param2 of MAV_CMD_COMPONENT_ARM_DISARM that forces disarming, even in flight. */
    public static final float FORCE_DISARM_MAGIC = 21196f;

    public static final int MAV_RESULT_ACCEPTED = 0;
    public static final int MAV_RESULT_TEMPORARILY_REJECTED = 1;
    public static final int MAV_RESULT_DENIED = 2;
    public static final int MAV_RESULT_UNSUPPORTED = 3;
    public static final int MAV_RESULT_FAILED = 4;
    public static final int MAV_RESULT_IN_PROGRESS = 5;
    public static final int MAV_RESULT_CANCELLED = 6;

    public static String resultName(int r) {
        switch (r) {
            case MAV_RESULT_ACCEPTED:
                return "accepted";
            case MAV_RESULT_TEMPORARILY_REJECTED:
                return "temporarily rejected";
            case MAV_RESULT_DENIED:
                return "denied";
            case MAV_RESULT_UNSUPPORTED:
                return "not supported";
            case MAV_RESULT_FAILED:
                return "failed";
            case MAV_RESULT_IN_PROGRESS:
                return "in progress";
            case MAV_RESULT_CANCELLED:
                return "cancelled";
            default:
                return "result " + r;
        }
    }

    private static final Charset ASCII = Charset.forName("US-ASCII");

    private static ByteBuffer le(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    public static ByteBuffer reader(byte[] payload) {
        return ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
    }

    // ---- builders (full-length payloads; the encoder truncates) ----

    public static byte[] heartbeat(int type, int autopilot, int baseMode, long customMode, int systemStatus) {
        ByteBuffer b = le(9);
        b.putInt((int) customMode).put((byte) type).put((byte) autopilot).put((byte) baseMode).put((byte) systemStatus).put((byte) 3);
        return b.array();
    }

    public static byte[] commandLong(int targetSys, int targetComp, int command, int confirmation, float... params) {
        ByteBuffer b = le(33);
        for (int i = 0; i < 7; i++) {
            b.putFloat(i < params.length ? params[i] : 0f);
        }
        b.putShort((short) command).put((byte) targetSys).put((byte) targetComp).put((byte) confirmation);
        return b.array();
    }

    public static byte[] manualControl(int target, int x, int y, int z, int r, int buttons) {
        ByteBuffer b = le(30);
        b.putShort((short) x).putShort((short) y).putShort((short) z).putShort((short) r).putShort((short) buttons).put((byte) target);
        return b.array();
    }

    public static byte[] requestDataStream(int targetSys, int targetComp, int streamId, int rateHz, boolean start) {
        ByteBuffer b = le(6);
        b.putShort((short) rateHz).put((byte) targetSys).put((byte) targetComp).put((byte) streamId).put((byte) (start ? 1 : 0));
        return b.array();
    }

    public static byte[] setMode(int targetSys, int baseMode, long customMode) {
        ByteBuffer b = le(6);
        b.putInt((int) customMode).put((byte) targetSys).put((byte) baseMode);
        return b.array();
    }

    public static byte[] paramRequestRead(int targetSys, int targetComp, String name) {
        ByteBuffer b = le(20);
        b.putShort((short) -1).put((byte) targetSys).put((byte) targetComp).put(paramId(name));
        return b.array();
    }

    public static byte[] paramSet(int targetSys, int targetComp, String name, float value, int type) {
        ByteBuffer b = le(23);
        b.putFloat(value).put((byte) targetSys).put((byte) targetComp).put(paramId(name)).put((byte) type);
        return b.array();
    }

    private static byte[] paramId(String name) {
        byte[] id = new byte[16];
        byte[] src = name.getBytes(ASCII);
        System.arraycopy(src, 0, id, 0, Math.min(16, src.length));
        return id;
    }

    // ---- readers ----

    public static String text(byte[] payload, int off, int maxLen) {
        int n = 0;
        while (n < maxLen && off + n < payload.length && payload[off + n] != 0) {
            n++;
        }
        return new String(payload, off, n, ASCII);
    }

    public static int u8(byte[] p, int off) {
        return p[off] & 0xff;
    }

    public static int u16(byte[] p, int off) {
        return (p[off] & 0xff) | (p[off + 1] & 0xff) << 8;
    }

    public static int i16(byte[] p, int off) {
        return (short) u16(p, off);
    }

    public static int i32(byte[] p, int off) {
        return u16(p, off) | u16(p, off + 2) << 16;
    }

    public static long u32(byte[] p, int off) {
        return i32(p, off) & 0xffffffffL;
    }

    public static float f32(byte[] p, int off) {
        return Float.intBitsToFloat(i32(p, off));
    }
}
