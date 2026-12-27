package com.robotnode.core;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Text commands, the same from the web page, the HTTP API (/cmd?c=...) and ground_station.py.
 * Case, spaces, '-', ':' and '=' don't matter ("set zoom 5" == "SET_ZOOM_5").
 */
public final class Commands {
    private Commands() {
    }

    public static final String HELP =
            "Camera: SWITCH_CAM_<n> (0 main, 1 front, 2 ultrawide, 3 telephoto), LENS_TELE, NEXT_CAM, SET_ZOOM_<x>, "
                    + "PAUSE_DETECTION, RESUME_DETECTION, TOGGLE_DETECTION, SET_FPS_<n>, SET_QUALITY_<10-100>, SET_CONF_<0.05-0.95>. "
                    + "Flight: ARM, DISARM, TAKEOFF_<metres>, LAND, RTL, HOLD, MODE_<name>, KILL_CONFIRM (emergency motor stop), "
                    + "FAILSAFE_<AUTO|RTL|LAND|HOLD|NONE>_<seconds>, FC_RECONNECT. Other: STATUS, PING, SHUTDOWN.";

    /** A parsed command: action, optional number and optional text argument. */
    public static final class Cmd {
        public final String action;
        public final double value;
        public final String text;

        Cmd(String action, double value, String text) {
            this.action = action;
            this.value = value;
            this.text = text;
        }

        public boolean isFlight() {
            return FLIGHT.contains("," + action + ",");
        }

        @Override
        public String toString() {
            return action + (Double.isNaN(value) ? "" : " " + value) + (text == null ? "" : " " + text);
        }
    }

    private static final String FLIGHT = ",arm,disarm,takeoff,land,rtl,hold,mode,kill,failsafe,fc_reconnect,";
    private static final Pattern CAM = Pattern.compile("(?:SWITCH_?)?(?:CAM(?:ERA)?|LENS)_?(\\d{1,2})");
    private static final Pattern LENS = Pattern.compile("(?:SWITCH_?)?(?:(?:CAM(?:ERA)?|LENS)_?)?(MAIN|1X|WIDE_?ANGLE|FRONT|SELFIE|ULTRA_?WIDE|UW|TELE|TELEPHOTO|ZOOM_?LENS)");
    private static final Pattern ZOOM = Pattern.compile("(?:SET_?)?ZOOM_?(\\d*\\.?\\d+)X?");
    private static final Pattern FPS = Pattern.compile("SET_?FPS_?(\\d+(?:\\.\\d+)?)");
    private static final Pattern QUALITY = Pattern.compile("SET_?(?:JPEG_?)?QUALITY_?(\\d{1,3})");
    private static final Pattern CONF = Pattern.compile("SET_?CONF(?:IDENCE)?_?(\\d*\\.?\\d+)");
    private static final Pattern TAKEOFF = Pattern.compile("TAKE_?OFF(?:_(\\d+(?:\\.\\d+)?)M?)?");
    private static final Pattern MODE = Pattern.compile("(?:SET_?)?(?:FLIGHT_?)?MODE_(.+)");
    private static final Pattern FAILSAFE = Pattern.compile("FAILSAFE_(AUTO|RTL|LAND|HOLD|NONE)(?:_(\\d+)S?)?");

    public static String normalize(String raw) {
        String c = raw == null ? "" : raw.trim().replaceAll("[\\s\\-:=]+", "_").toUpperCase(Locale.ROOT);
        int a = 0;
        int b = c.length();
        while (a < b && c.charAt(a) == '_') {
            a++;
        }
        while (b > a && c.charAt(b - 1) == '_') {
            b--;
        }
        return c.substring(a, b);
    }

    /** Parses a command; unknown commands give action "unknown" with the normalised text. */
    public static Cmd parse(String raw) {
        String c = normalize(raw);
        Matcher m;
        if ((m = CAM.matcher(c)).matches()) {
            return new Cmd("switch", Integer.parseInt(m.group(1)), null);
        }
        if ((m = LENS.matcher(c)).matches()) {
            String l = m.group(1);
            int idx = l.equals("MAIN") || l.equals("1X") || l.startsWith("WIDE") ? 0
                    : l.equals("FRONT") || l.equals("SELFIE") ? 1
                    : l.startsWith("ULTRA") || l.equals("UW") ? 2 : 3;
            return new Cmd("switch", idx, null);
        }
        if (c.equals("NEXT_CAM") || c.equals("NEXT_CAMERA") || c.equals("CYCLE_CAM") || c.equals("NEXT_LENS")) {
            return new Cmd("next", Double.NaN, null);
        }
        if ((m = ZOOM.matcher(c)).matches()) {
            return new Cmd("zoom", Double.parseDouble(m.group(1)), null);
        }
        if (c.equals("PAUSE_DETECTION") || c.equals("PAUSE") || c.equals("DETECTION_OFF") || c.equals("STOP_DETECTION")) {
            return new Cmd("detect", 0, null);
        }
        if (c.equals("RESUME_DETECTION") || c.equals("RESUME") || c.equals("DETECTION_ON") || c.equals("START_DETECTION")) {
            return new Cmd("detect", 1, null);
        }
        if (c.equals("TOGGLE_DETECTION") || c.equals("TOGGLE")) {
            return new Cmd("toggle", Double.NaN, null);
        }
        if ((m = FPS.matcher(c)).matches()) {
            return new Cmd("fps", Double.parseDouble(m.group(1)), null);
        }
        if ((m = QUALITY.matcher(c)).matches()) {
            return new Cmd("quality", Integer.parseInt(m.group(1)), null);
        }
        if ((m = CONF.matcher(c)).matches()) {
            double v = Double.parseDouble(m.group(1));
            return new Cmd("conf", v > 1.0 ? v / 100.0 : v, null);
        }
        // flight
        if (c.equals("ARM")) {
            return new Cmd("arm", Double.NaN, null);
        }
        if (c.equals("DISARM")) {
            return new Cmd("disarm", Double.NaN, null);
        }
        if ((m = TAKEOFF.matcher(c)).matches()) {
            return new Cmd("takeoff", m.group(1) == null ? Double.NaN : Double.parseDouble(m.group(1)), null);
        }
        if (c.equals("LAND")) {
            return new Cmd("land", Double.NaN, null);
        }
        if (c.equals("RTL") || c.equals("RETURN") || c.equals("RETURN_HOME") || c.equals("RETURN_TO_LAUNCH") || c.equals("GO_HOME")) {
            return new Cmd("rtl", Double.NaN, null);
        }
        if (c.equals("HOLD") || c.equals("BRAKE") || c.equals("STOP") || c.equals("HOLD_POSITION")) {
            return new Cmd("hold", Double.NaN, null);
        }
        if (c.equals("KILL") || c.equals("EMERGENCY_STOP") || c.equals("ESTOP") || c.equals("KILL_MOTORS")) {
            return new Cmd("kill", 0, null);
        }
        if (c.equals("KILL_CONFIRM") || c.equals("EMERGENCY_STOP_CONFIRM") || c.equals("ESTOP_CONFIRM") || c.equals("KILL_MOTORS_CONFIRM")) {
            return new Cmd("kill", 1, null);
        }
        if ((m = FAILSAFE.matcher(c)).matches()) {
            return new Cmd("failsafe", m.group(2) == null ? Double.NaN : Double.parseDouble(m.group(2)), m.group(1));
        }
        if ((m = MODE.matcher(c)).matches()) {
            return new Cmd("mode", Double.NaN, m.group(1));
        }
        if (c.equals("FC_RECONNECT") || c.equals("RECONNECT_FC") || c.equals("RECONNECT")) {
            return new Cmd("fc_reconnect", Double.NaN, null);
        }
        if (c.equals("STATUS") || c.equals("PING")) {
            return new Cmd(c.toLowerCase(Locale.ROOT), Double.NaN, null);
        }
        if (c.equals("SHUTDOWN") || c.equals("STOP_NODE") || c.equals("QUIT")) {
            return new Cmd("shutdown", Double.NaN, null);
        }
        return new Cmd("unknown", Double.NaN, c);
    }
}
