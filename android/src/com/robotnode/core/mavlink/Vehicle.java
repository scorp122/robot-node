package com.robotnode.core.mavlink;

import com.robotnode.core.Json;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Live state of the connected vehicle, updated from MAVLink messages. Thread-safe (synchronised). */
public final class Vehicle {
    public static final long HEARTBEAT_TIMEOUT_MS = 3000;
    private static final int MAX_MESSAGES = 40;

    // identity
    private int sysId = -1;
    private int compId = -1;
    private int autopilot = -1;
    private int mavType = -1;
    private MavModes.Profile profile = MavModes.profile(MavMsg.MAV_AUTOPILOT_ARDUPILOTMEGA, 2);
    private long lastHeartbeatMs;
    private boolean everConnected;
    // status
    private boolean armed;
    private long customMode = -1;
    private int systemStatus;
    private int landedState;   // EXTENDED_SYS_STATE: 0 unknown, 1 on ground, 2 in air, 3 taking off, 4 landing
    private double batteryV = Double.NaN;
    private double batteryA = Double.NaN;
    private int batteryPct = -1;
    private int gpsFix;
    private int gpsSats = -1;
    private double hdop = Double.NaN;
    private double lat = Double.NaN;
    private double lon = Double.NaN;
    private double altRel = Double.NaN;
    private double altMsl = Double.NaN;
    private double roll = Double.NaN;
    private double pitch = Double.NaN;
    private double yaw = Double.NaN;
    private double groundSpeed = Double.NaN;
    private double airSpeed = Double.NaN;
    private double climb = Double.NaN;
    private int heading = -1;
    private int throttle = -1;
    private double homeLat = Double.NaN;
    private double homeLon = Double.NaN;
    private double homeAlt = Double.NaN;
    private int rcRssi = -1;
    private int rcChannels = -1;
    private long lastAttitudeMs;
    private long lastPositionMs;
    // messages shown in the UI (flight controller STATUSTEXT and the app's own notes)
    private final ArrayDeque<Map<String, Object>> messages = new ArrayDeque<Map<String, Object>>();
    private long messageSeq;
    private int lastAckCommand = -1;
    private int lastAckResult = -1;

    /** Feeds one packet from the target system. Returns true for an autopilot heartbeat. */
    public synchronized boolean update(MavCodec.Packet p, long nowMs) {
        byte[] d = p.payload;
        switch (p.msgId) {
            case MavMsg.HEARTBEAT: {
                int type = MavMsg.u8(d, 4);
                int ap = MavMsg.u8(d, 5);
                if (type == MavMsg.MAV_TYPE_GCS || ap == MavMsg.MAV_AUTOPILOT_INVALID) {
                    return false;   // another ground station, a camera, a gimbal...
                }
                if (type != mavType || ap != autopilot) {
                    mavType = type;
                    autopilot = ap;
                    profile = MavModes.profile(ap, type);
                }
                sysId = p.sysId;
                compId = p.compId;
                customMode = MavMsg.u32(d, 0);
                boolean nowArmed = (MavMsg.u8(d, 6) & MavMsg.MAV_MODE_FLAG_SAFETY_ARMED) != 0;
                if (everConnected && nowArmed != armed) {
                    note(5, nowArmed ? "Armed" : "Disarmed", nowMs);
                }
                armed = nowArmed;
                systemStatus = MavMsg.u8(d, 7);
                if (!everConnected || nowMs - lastHeartbeatMs > HEARTBEAT_TIMEOUT_MS) {
                    note(6, "Flight controller connected: " + describe(), nowMs);
                }
                everConnected = true;
                lastHeartbeatMs = nowMs;
                return true;
            }
            case MavMsg.SYS_STATUS: {
                int mv = MavMsg.u16(d, 14);
                int ca = MavMsg.i16(d, 16);
                batteryV = mv == 0xffff ? Double.NaN : mv / 1000.0;
                batteryA = ca == -1 ? Double.NaN : ca / 100.0;
                batteryPct = (byte) d[30];
                break;
            }
            case MavMsg.GPS_RAW_INT: {
                gpsFix = MavMsg.u8(d, 28);
                int sats = MavMsg.u8(d, 29);
                gpsSats = sats == 255 ? -1 : sats;
                int eph = MavMsg.u16(d, 20);
                hdop = eph == 0xffff ? Double.NaN : eph / 100.0;
                break;
            }
            case MavMsg.ATTITUDE:
                roll = Math.toDegrees(MavMsg.f32(d, 4));
                pitch = Math.toDegrees(MavMsg.f32(d, 8));
                yaw = Math.toDegrees(MavMsg.f32(d, 12));
                lastAttitudeMs = nowMs;
                break;
            case MavMsg.GLOBAL_POSITION_INT: {
                int la = MavMsg.i32(d, 4);
                int lo = MavMsg.i32(d, 8);
                if (la != 0 || lo != 0) {
                    lat = la / 1e7;
                    lon = lo / 1e7;
                }
                altMsl = MavMsg.i32(d, 12) / 1000.0;
                altRel = MavMsg.i32(d, 16) / 1000.0;
                int hdg = MavMsg.u16(d, 26);
                if (hdg != 0xffff) {
                    heading = hdg / 100;
                }
                lastPositionMs = nowMs;
                break;
            }
            case MavMsg.VFR_HUD:
                airSpeed = MavMsg.f32(d, 0);
                groundSpeed = MavMsg.f32(d, 4);
                climb = MavMsg.f32(d, 12);
                heading = MavMsg.i16(d, 16);
                throttle = MavMsg.u16(d, 18);
                break;
            case MavMsg.HOME_POSITION:
                homeLat = MavMsg.i32(d, 0) / 1e7;
                homeLon = MavMsg.i32(d, 4) / 1e7;
                homeAlt = MavMsg.i32(d, 8) / 1000.0;
                break;
            case MavMsg.EXTENDED_SYS_STATE:
                landedState = MavMsg.u8(d, 1);
                break;
            case MavMsg.RC_CHANNELS:
                rcChannels = MavMsg.u8(d, 40);
                rcRssi = MavMsg.u8(d, 41);
                break;
            case MavMsg.STATUSTEXT:
                addMessage(MavMsg.u8(d, 0), "fc", MavMsg.text(d, 1, 50), nowMs);
                break;
            case MavMsg.COMMAND_ACK:
                lastAckCommand = MavMsg.u16(d, 0);
                lastAckResult = MavMsg.u8(d, 2);
                break;
            default:
                break;
        }
        return false;
    }

    private String describe() {
        String ap = autopilot == MavMsg.MAV_AUTOPILOT_PX4 ? "PX4" : autopilot == MavMsg.MAV_AUTOPILOT_ARDUPILOTMEGA ? "ArduPilot" : "autopilot " + autopilot;
        return ap + " " + profile.kind.label + " (system " + sysId + ")";
    }

    /** Adds a message from the app itself (shown in the UI next to flight controller messages). */
    public synchronized void note(int severity, String text, long nowMs) {
        addMessage(severity, "app", text, nowMs);
    }

    private void addMessage(int severity, String source, String text, long nowMs) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", ++messageSeq);
        m.put("t", nowMs);
        m.put("sev", severity);
        m.put("src", source);
        m.put("text", text);
        messages.addLast(m);
        while (messages.size() > MAX_MESSAGES) {
            messages.removeFirst();
        }
    }

    public synchronized void linkLost(long nowMs) {
        if (everConnected && nowMs - lastHeartbeatMs < HEARTBEAT_TIMEOUT_MS) {
            note(4, "Link to the flight controller lost", nowMs);
        }
        lastHeartbeatMs = 0;
    }

    public synchronized boolean connected(long nowMs) {
        return lastHeartbeatMs > 0 && nowMs - lastHeartbeatMs <= HEARTBEAT_TIMEOUT_MS;
    }

    public synchronized long heartbeatAge(long nowMs) {
        return lastHeartbeatMs > 0 ? nowMs - lastHeartbeatMs : -1;
    }

    public synchronized long attitudeAge(long nowMs) {
        return lastAttitudeMs > 0 ? nowMs - lastAttitudeMs : Long.MAX_VALUE;
    }

    public synchronized int sysId() {
        return sysId;
    }

    public synchronized int compId() {
        return compId;
    }

    public synchronized MavModes.Profile profile() {
        return profile;
    }

    public synchronized boolean armed() {
        return armed;
    }

    public synchronized long customMode() {
        return customMode;
    }

    public synchronized String mode() {
        return customMode < 0 ? "" : profile.name(customMode);
    }

    public synchronized boolean hasPositionFix() {
        return gpsFix >= 3;
    }

    public synchronized boolean homeKnown() {
        return !Double.isNaN(homeLat);
    }

    public synchronized double altMsl() {
        return altMsl;
    }

    public synchronized int landedState() {
        return landedState;
    }

    public synchronized int lastAckResult(int command) {
        return lastAckCommand == command ? lastAckResult : -1;
    }

    /** JSON-ready snapshot for the web UI. */
    public synchronized Map<String, Object> snapshot(long nowMs) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        boolean conn = connected(nowMs);
        m.put("connected", conn);
        m.put("heartbeat_age_ms", heartbeatAge(nowMs));
        m.put("sysid", sysId);
        m.put("autopilot", autopilot == MavMsg.MAV_AUTOPILOT_PX4 ? "PX4" : autopilot == MavMsg.MAV_AUTOPILOT_ARDUPILOTMEGA ? "ArduPilot" : autopilot < 0 ? "" : "other");
        m.put("mav_type", mavType);
        m.put("kind", profile.kind.label);
        m.put("armed", armed);
        m.put("mode", customMode < 0 ? "" : profile.name(customMode));
        m.put("modes", profile.menu);
        m.put("stick_modes", profile.stickModes);
        m.put("sticks_ok", customMode >= 0 && profile.sticksAllowed(profile.name(customMode)));
        m.put("can_takeoff", profile.canTakeoff);
        m.put("can_land", profile.landMode != null);
        m.put("hold_mode", hasPositionFix() ? profile.holdMode : profile.holdFallback);
        m.put("return_mode", profile.returnMode);
        m.put("system_status", statusName(systemStatus));
        m.put("landed", landedName(landedState));
        Map<String, Object> bat = new LinkedHashMap<String, Object>();
        bat.put("v", Json.round(batteryV, 2));
        bat.put("a", Json.round(batteryA, 1));
        bat.put("pct", batteryPct);
        m.put("battery", bat);
        Map<String, Object> gps = new LinkedHashMap<String, Object>();
        gps.put("fix", gpsFix);
        gps.put("fix_name", fixName(gpsFix));
        gps.put("sats", gpsSats);
        gps.put("hdop", Json.round(hdop, 1));
        m.put("gps", gps);
        Map<String, Object> pos = new LinkedHashMap<String, Object>();
        pos.put("lat", Json.round(lat, 7));
        pos.put("lon", Json.round(lon, 7));
        pos.put("alt", Json.round(altRel, 1));
        pos.put("alt_msl", Json.round(altMsl, 1));
        pos.put("age_ms", lastPositionMs > 0 ? nowMs - lastPositionMs : -1);
        m.put("pos", pos);
        Map<String, Object> att = new LinkedHashMap<String, Object>();
        att.put("roll", Json.round(roll, 1));
        att.put("pitch", Json.round(pitch, 1));
        att.put("yaw", Json.round(yaw, 1));
        m.put("att", att);
        m.put("heading", heading);
        m.put("ground_speed", Json.round(groundSpeed, 1));
        m.put("air_speed", Json.round(airSpeed, 1));
        m.put("climb", Json.round(climb, 1));
        m.put("throttle", throttle);
        Map<String, Object> home = new LinkedHashMap<String, Object>();
        home.put("lat", Json.round(homeLat, 7));
        home.put("lon", Json.round(homeLon, 7));
        home.put("dist", Json.round(distanceM(lat, lon, homeLat, homeLon), 1));
        m.put("home", home);
        Map<String, Object> rc = new LinkedHashMap<String, Object>();
        rc.put("channels", rcChannels);
        rc.put("rssi", rcRssi);
        m.put("rc", rc);
        m.put("messages", new ArrayList<Map<String, Object>>(messages));
        return m;
    }

    public synchronized List<Map<String, Object>> messagesAfter(long id) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> m : messages) {
            if ((Long) m.get("id") > id) {
                out.add(m);
            }
        }
        return out;
    }

    static double distanceM(double lat1, double lon1, double lat2, double lon2) {
        if (Double.isNaN(lat1) || Double.isNaN(lat2)) {
            return Double.NaN;
        }
        double r = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * r * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    static String fixName(int fix) {
        switch (fix) {
            case 0:
            case 1:
                return "no fix";
            case 2:
                return "2D";
            case 3:
                return "3D";
            case 4:
                return "DGPS";
            case 5:
                return "RTK float";
            case 6:
                return "RTK fixed";
            default:
                return "fix " + fix;
        }
    }

    static String statusName(int s) {
        switch (s) {
            case 1:
                return "booting";
            case 2:
                return "calibrating";
            case 3:
                return "standby";
            case 4:
                return "active";
            case 5:
                return "critical";
            case 6:
                return "emergency";
            case 7:
                return "power off";
            case 8:
                return "terminated";
            default:
                return "unknown";
        }
    }

    static String landedName(int s) {
        switch (s) {
            case 1:
                return "on_ground";
            case 2:
                return "in_air";
            case 3:
                return "taking_off";
            case 4:
                return "landing";
            default:
                return "unknown";
        }
    }
}
