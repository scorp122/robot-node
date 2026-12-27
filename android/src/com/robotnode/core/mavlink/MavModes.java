package com.robotnode.core.mavlink;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Vehicle classes and flight modes for ArduPilot (Copter, Plane, Rover/Boat, Sub) and PX4, plus what
 * the app's buttons map to on each: which mode means "hold", "return", "land", and in which modes
 * the on-screen sticks are allowed (modes where centred sticks mean "stay put", never modes where
 * the pilot sets raw throttle).
 */
public final class MavModes {
    private MavModes() {
    }

    public enum Kind {
        COPTER("copter"), PLANE("plane"), ROVER("rover"), BOAT("boat"), SUB("sub"), OTHER("vehicle");

        public final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    /** MAV_TYPE -> vehicle class. */
    public static Kind kind(int mavType) {
        switch (mavType) {
            case 2:  // quadrotor
            case 3:  // coaxial
            case 4:  // helicopter
            case 13: // hexarotor
            case 14: // octorotor
            case 15: // tricopter
            case 29: // dodecarotor
            case 35: // decarotor
            case 43: // generic multirotor
                return Kind.COPTER;
            case 1:  // fixed wing
            case 19: // VTOL types (ArduPlane QuadPlane reports these)
            case 20:
            case 21:
            case 22:
            case 23:
            case 24:
            case 25:
                return Kind.PLANE;
            case 10:
                return Kind.ROVER;
            case 11:
                return Kind.BOAT;
            case 12:
                return Kind.SUB;
            default:
                return Kind.OTHER;
        }
    }

    private static Map<String, Integer> map(Object... kv) {
        Map<String, Integer> m = new LinkedHashMap<String, Integer>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], (Integer) kv[i + 1]);
        }
        return Collections.unmodifiableMap(m);
    }

    static final Map<String, Integer> COPTER = map(
            "STABILIZE", 0, "ACRO", 1, "ALT_HOLD", 2, "AUTO", 3, "GUIDED", 4, "LOITER", 5, "RTL", 6, "CIRCLE", 7,
            "LAND", 9, "DRIFT", 11, "SPORT", 13, "FLIP", 14, "AUTOTUNE", 15, "POSHOLD", 16, "BRAKE", 17, "THROW", 18,
            "AVOID_ADSB", 19, "GUIDED_NOGPS", 20, "SMART_RTL", 21, "FLOWHOLD", 22, "FOLLOW", 23, "ZIGZAG", 24,
            "SYSTEMID", 25, "AUTOROTATE", 26, "AUTO_RTL", 27, "TURTLE", 28);
    static final Map<String, Integer> PLANE = map(
            "MANUAL", 0, "CIRCLE", 1, "STABILIZE", 2, "TRAINING", 3, "ACRO", 4, "FBWA", 5, "FBWB", 6, "CRUISE", 7,
            "AUTOTUNE", 8, "AUTO", 10, "RTL", 11, "LOITER", 12, "TAKEOFF", 13, "AVOID_ADSB", 14, "GUIDED", 15,
            "INITIALISING", 16, "QSTABILIZE", 17, "QHOVER", 18, "QLOITER", 19, "QLAND", 20, "QRTL", 21,
            "QAUTOTUNE", 22, "QACRO", 23, "THERMAL", 24, "LOITER_ALT_QLAND", 25);
    static final Map<String, Integer> ROVER = map(
            "MANUAL", 0, "ACRO", 1, "STEERING", 3, "HOLD", 4, "LOITER", 5, "FOLLOW", 6, "SIMPLE", 7, "DOCK", 8,
            "CIRCLE", 9, "AUTO", 10, "RTL", 11, "SMART_RTL", 12, "GUIDED", 15, "INITIALISING", 16);
    static final Map<String, Integer> SUB = map(
            "STABILIZE", 0, "ACRO", 1, "ALT_HOLD", 2, "AUTO", 3, "GUIDED", 4, "CIRCLE", 7, "SURFACE", 9,
            "POSHOLD", 16, "MANUAL", 19, "MOTOR_DETECT", 20, "SURFTRAK", 21);
    /** PX4: name -> (main mode << 16 | sub mode << 24). */
    static final Map<String, Integer> PX4 = map(
            "MANUAL", px4(1, 0), "ALTCTL", px4(2, 0), "POSCTL", px4(3, 0), "AUTO.READY", px4(4, 1),
            "AUTO.TAKEOFF", px4(4, 2), "AUTO.LOITER", px4(4, 3), "AUTO.MISSION", px4(4, 4), "AUTO.RTL", px4(4, 5),
            "AUTO.LAND", px4(4, 6), "AUTO.FOLLOW_TARGET", px4(4, 8), "AUTO.PRECLAND", px4(4, 9), "ACRO", px4(5, 0),
            "OFFBOARD", px4(6, 0), "STABILIZED", px4(7, 0), "RATTITUDE", px4(8, 0));

    static int px4(int main, int sub) {
        return (main << 16) | (sub << 24);
    }

    /** Describes how the app drives one particular autopilot + vehicle class. */
    public static final class Profile {
        public final boolean px4;
        public final Kind kind;
        public final Map<String, Integer> modes;
        public final String holdMode;      // "Hold position"
        public final String holdFallback;  // when there is no position fix
        public final String returnMode;
        public final String landMode;      // null: no land button
        public final String guidedMode;    // mode for TAKEOFF
        public final boolean canTakeoff;
        public final List<String> stickModes;
        public final List<String> menu;    // modes offered in the UI, most useful first

        Profile(boolean px4, Kind kind, Map<String, Integer> modes, String hold, String holdFallback, String ret,
                String land, String guided, boolean takeoff, String[] sticks, String[] menu) {
            this.px4 = px4;
            this.kind = kind;
            this.modes = modes;
            this.holdMode = hold;
            this.holdFallback = holdFallback;
            this.returnMode = ret;
            this.landMode = land;
            this.guidedMode = guided;
            this.canTakeoff = takeoff;
            List<String> s = new ArrayList<String>();
            Collections.addAll(s, sticks);
            this.stickModes = Collections.unmodifiableList(s);
            List<String> m = new ArrayList<String>();
            Collections.addAll(m, menu);
            this.menu = Collections.unmodifiableList(m);
        }

        public String name(long customMode) {
            for (Map.Entry<String, Integer> e : modes.entrySet()) {
                if (px4 ? (e.getValue() & 0xffff0000) == (customMode & 0xffff0000L) : e.getValue() == customMode) {
                    return e.getKey();
                }
            }
            if (px4) {   // AUTO with an unlisted sub mode, etc.
                return "MODE_" + Long.toHexString(customMode);
            }
            return "MODE_" + customMode;
        }

        /** Custom mode number for a name (case-insensitive), or -1. */
        public long number(String name) {
            Integer v = modes.get(name.trim().toUpperCase(Locale.ROOT));
            return v == null ? -1 : v & 0xffffffffL;
        }

        public boolean sticksAllowed(String mode) {
            return stickModes.contains(mode);
        }
    }

    private static final Profile AP_COPTER = new Profile(false, Kind.COPTER, COPTER, "BRAKE", "ALT_HOLD", "RTL", "LAND",
            "GUIDED", true, new String[]{"LOITER", "POSHOLD", "ALT_HOLD", "FLOWHOLD"},
            new String[]{"LOITER", "POSHOLD", "ALT_HOLD", "GUIDED", "BRAKE", "RTL", "SMART_RTL", "LAND", "AUTO"});
    private static final Profile AP_PLANE = new Profile(false, Kind.PLANE, PLANE, "LOITER", "LOITER", "RTL", "QLAND",
            "GUIDED", false, new String[]{"FBWA", "FBWB", "CRUISE", "QHOVER", "QLOITER"},
            new String[]{"FBWA", "FBWB", "CRUISE", "LOITER", "RTL", "AUTO", "GUIDED", "QLOITER", "QHOVER", "QLAND", "QRTL"});
    private static final Profile AP_ROVER = new Profile(false, Kind.ROVER, ROVER, "HOLD", "HOLD", "RTL", null,
            "GUIDED", false, new String[]{"MANUAL", "STEERING", "ACRO"},
            new String[]{"MANUAL", "STEERING", "HOLD", "LOITER", "RTL", "SMART_RTL", "AUTO", "GUIDED", "ACRO"});
    private static final Profile AP_BOAT = new Profile(false, Kind.BOAT, ROVER, "LOITER", "HOLD", "RTL", null,
            "GUIDED", false, new String[]{"MANUAL", "STEERING", "ACRO"},
            new String[]{"MANUAL", "STEERING", "LOITER", "HOLD", "RTL", "SMART_RTL", "AUTO", "GUIDED", "ACRO"});
    private static final Profile AP_SUB = new Profile(false, Kind.SUB, SUB, "POSHOLD", "ALT_HOLD", "SURFACE", null,
            "GUIDED", false, new String[]{"MANUAL", "STABILIZE", "ALT_HOLD", "POSHOLD"},
            new String[]{"MANUAL", "STABILIZE", "ALT_HOLD", "POSHOLD", "SURFACE", "AUTO", "GUIDED"});
    private static final Profile AP_OTHER = new Profile(false, Kind.OTHER, COPTER, "LOITER", "ALT_HOLD", "RTL", "LAND",
            "GUIDED", false, new String[0], new String[]{"LOITER", "RTL", "LAND"});
    private static final Profile PX4_ANY = new Profile(true, Kind.COPTER, PX4, "AUTO.LOITER", "ALTCTL", "AUTO.RTL",
            "AUTO.LAND", "AUTO.LOITER", true, new String[]{"POSCTL", "ALTCTL"},
            new String[]{"POSCTL", "ALTCTL", "AUTO.LOITER", "AUTO.RTL", "AUTO.LAND", "AUTO.MISSION"});

    public static Profile profile(int autopilot, int mavType) {
        Kind k = kind(mavType);
        if (autopilot == MavMsg.MAV_AUTOPILOT_PX4) {
            if (k == Kind.COPTER) {
                return PX4_ANY;
            }
            return new Profile(true, k, PX4, "AUTO.LOITER", "ALTCTL", "AUTO.RTL", k == Kind.PLANE ? null : "AUTO.LAND",
                    "AUTO.LOITER", false, new String[]{"POSCTL", "ALTCTL"}, PX4_ANY.menu.toArray(new String[0]));
        }
        switch (k) {
            case COPTER:
                return AP_COPTER;
            case PLANE:
                return AP_PLANE;
            case ROVER:
                return AP_ROVER;
            case BOAT:
                return AP_BOAT;
            case SUB:
                return AP_SUB;
            default:
                return AP_OTHER;
        }
    }

    /**
     * Stick values (each -1..1: forward, right, up, yaw) -> MANUAL_CONTROL x, y, z, r for this vehicle.
     * Copter/plane/sub/PX4: x pitch, y roll, z throttle 0..1000 with 500 = hold height, r yaw.
     * Rover/boat (ArduPilot): y steering, z throttle -1000..1000 with 0 = stop.
     */
    public static int[] manualControl(Profile p, float fwd, float right, float up, float yaw) {
        fwd = clamp(fwd);
        right = clamp(right);
        up = clamp(up);
        yaw = clamp(yaw);
        if (!p.px4 && (p.kind == Kind.ROVER || p.kind == Kind.BOAT)) {
            float steer = Math.abs(yaw) > Math.abs(right) ? yaw : right;
            return new int[]{0, Math.round(steer * 1000), Math.round(fwd * 1000), 0};
        }
        return new int[]{Math.round(fwd * 1000), Math.round(right * 1000), Math.round(500 + up * 500), Math.round(yaw * 1000)};
    }

    private static float clamp(float v) {
        return Float.isNaN(v) ? 0f : Math.max(-1f, Math.min(1f, v));
    }
}
