package com.robotnode.core.mavlink;

import com.robotnode.core.Logs;
import com.robotnode.core.link.ByteLink;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Talks MAVLink to the flight controller: keeps the link open (reconnecting as needed), sends a
 * ground-station heartbeat, asks for telemetry, tracks the vehicle, and runs commands with
 * acknowledgement and retries. The phone identifies as system 255, the default ground-station id
 * that ArduPilot accepts stick input from (MAV_GCS_SYSID / SYSID_MYGCS).
 */
public final class FlightLink {
    private static final String TAG = "mavlink";
    public static final int MY_SYSID = 255;
    public static final int MY_COMPID = 190;

    /** Outcome of a command, shown to the operator. */
    public static final class Result {
        public final boolean ok;
        public final String message;

        public Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }
    }

    private static final class PendingAck {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile int result = -1;
    }

    private final ByteLink.Factory factory;
    private final Vehicle vehicle = new Vehicle();
    private final MavCodec.Encoder encoder = new MavCodec.Encoder(MY_SYSID, MY_COMPID);
    private final ConcurrentHashMap<Integer, PendingAck> pending = new ConcurrentHashMap<Integer, PendingAck>();
    private final Object writeLock = new Object();
    private volatile ByteLink link;
    private volatile boolean running;
    private volatile String state = "stopped";
    private volatile String lastError;
    private volatile long rxPackets;
    private volatile long crcErrors;
    private volatile long v1Packets;
    private Thread reader;
    private Thread ticker;
    private volatile long lastStreamRequest;
    private volatile long lastHomeRequest;
    private volatile boolean targetKnown;

    public FlightLink(ByteLink.Factory factory) {
        this.factory = factory;
    }

    public Vehicle vehicle() {
        return vehicle;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        reader = new Thread(new Runnable() {
            @Override
            public void run() {
                readLoop();
            }
        }, "mavlink-read");
        reader.setDaemon(true);
        reader.start();
        ticker = new Thread(new Runnable() {
            @Override
            public void run() {
                tickLoop();
            }
        }, "mavlink-tick");
        ticker.setDaemon(true);
        ticker.start();
    }

    public void stop() {
        Thread r;
        Thread t;
        synchronized (this) {
            running = false;
            r = reader;
            t = ticker;
        }
        closeLink();
        for (Thread th : new Thread[]{r, t}) {
            if (th != null) {
                th.interrupt();
                try {
                    th.join(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        state = "stopped";
    }

    /** Drops the current connection; the reader reconnects. */
    public void reconnect() {
        closeLink();
    }

    private void closeLink() {
        ByteLink l = link;
        if (l != null) {
            try {
                l.close();
            } catch (IOException ignored) {
                // closing anyway
            }
        }
    }

    private void readLoop() {
        byte[] buf = new byte[2048];
        long backoff = 1000;
        while (running) {
            ByteLink l = null;
            MavCodec.Parser parser = new MavCodec.Parser();
            try {
                state = "connecting";
                l = factory.open();
                link = l;
                state = "open";
                lastError = null;
                Logs.i(TAG, "Link open: " + l.describe());
                backoff = 1000;
                MavCodec.Parser.Listener listener = new MavCodec.Parser.Listener() {
                    @Override
                    public void onPacket(MavCodec.Packet p) {
                        handle(p);
                    }
                };
                while (running) {
                    int n = l.read(buf);
                    if (n < 0) {
                        throw new IOException("link closed");
                    }
                    if (n > 0) {
                        parser.feed(buf, 0, n, listener);
                        crcErrors = parser.crcErrors;
                    }
                }
            } catch (IOException e) {
                if (running) {
                    lastError = e.getMessage() == null ? e.toString() : e.getMessage();
                    if (Logs.ready("mav-link-err", 15000)) {
                        Logs.w(TAG, "Link: " + lastError);
                    }
                }
            } catch (RuntimeException e) {
                lastError = e.toString();
                Logs.e(TAG, "Link failed", e);
            } finally {
                link = null;
                if (l != null) {
                    try {
                        l.close();
                    } catch (IOException ignored) {
                        // already broken
                    }
                }
                vehicle.linkLost(System.currentTimeMillis());
                targetKnown = false;
                state = running ? "reconnecting" : "stopped";
            }
            sleep(backoff);
            backoff = Math.min(backoff * 2, 5000);
        }
    }

    private void handle(MavCodec.Packet p) {
        rxPackets++;
        if (!p.v2) {
            v1Packets++;
        }
        long now = System.currentTimeMillis();
        int target = vehicle.sysId();
        if (p.msgId == MavMsg.HEARTBEAT) {
            int type = MavMsg.u8(p.payload, 4);
            int ap = MavMsg.u8(p.payload, 5);
            boolean autopilot = type != MavMsg.MAV_TYPE_GCS && ap != MavMsg.MAV_AUTOPILOT_INVALID;
            // follow the first autopilot we hear, or a new one once the old one has gone quiet
            if (autopilot && (target < 0 || target == p.sysId || !vehicle.connected(now))) {
                if (vehicle.update(p, now) && !targetKnown) {
                    targetKnown = true;
                    encoder.setV1(!p.v2);
                    lastStreamRequest = 0;   // ask for telemetry right away
                }
                if (p.v2 && encoder.isV1()) {
                    encoder.setV1(false);
                }
            }
            return;
        }
        if (target >= 0 && p.sysId != target) {
            return;
        }
        if (p.msgId == MavMsg.COMMAND_ACK) {
            int cmd = MavMsg.u16(p.payload, 0);
            PendingAck pa = pending.get(cmd);
            if (pa != null) {
                pa.result = MavMsg.u8(p.payload, 2);
                if (pa.result != MavMsg.MAV_RESULT_IN_PROGRESS) {
                    pa.latch.countDown();
                }
            }
        }
        vehicle.update(p, now);
    }

    private void tickLoop() {
        long lastBeat = 0;
        while (running) {
            long now = System.currentTimeMillis();
            if (now - lastBeat >= 1000) {
                lastBeat = now;
                send(MavMsg.HEARTBEAT, MavMsg.heartbeat(MavMsg.MAV_TYPE_GCS, MavMsg.MAV_AUTOPILOT_INVALID, 0, 0, MavMsg.MAV_STATE_ACTIVE));
            }
            if (vehicle.connected(now)) {
                boolean stale = vehicle.attitudeAge(now) > 4000;
                if (lastStreamRequest == 0 || (stale && now - lastStreamRequest > 10000)) {
                    lastStreamRequest = now;
                    requestStreams();
                }
                if (!vehicle.homeKnown() && now - lastHomeRequest > 5000) {
                    lastHomeRequest = now;
                    sendCommand(MavMsg.MAV_CMD_REQUEST_MESSAGE, 0, MavMsg.HOME_POSITION);
                }
            }
            sleep(100);
        }
    }

    /** Asks the autopilot for the telemetry the UI shows (ArduPilot stream groups plus message intervals). */
    private void requestStreams() {
        int ts = vehicle.sysId();
        int tc = vehicle.compId();
        send(MavMsg.REQUEST_DATA_STREAM, MavMsg.requestDataStream(ts, tc, 0, 4, true));
        int[][] intervals = {
                {MavMsg.ATTITUDE, 200_000}, {MavMsg.GLOBAL_POSITION_INT, 200_000}, {MavMsg.VFR_HUD, 250_000},
                {MavMsg.SYS_STATUS, 500_000}, {MavMsg.GPS_RAW_INT, 500_000}, {MavMsg.EXTENDED_SYS_STATE, 1_000_000},
                {MavMsg.RC_CHANNELS, 1_000_000}, {MavMsg.HOME_POSITION, 5_000_000},
        };
        for (int[] iv : intervals) {
            sendCommand(MavMsg.MAV_CMD_SET_MESSAGE_INTERVAL, 0, iv[0], iv[1]);
        }
    }

    /** Sends a message; false if there is no open link. */
    public boolean send(int msgId, byte[] payload) {
        ByteLink l = link;
        if (l == null) {
            return false;
        }
        byte[] frame = encoder.frame(msgId, payload);
        synchronized (writeLock) {
            try {
                l.write(frame);
                return true;
            } catch (IOException e) {
                if (Logs.ready("mav-write", 10000)) {
                    Logs.w(TAG, "write failed: " + e.getMessage());
                }
                return false;
            }
        }
    }

    /** Fire-and-forget COMMAND_LONG. */
    public boolean sendCommand(int command, int confirmation, float... params) {
        return send(MavMsg.COMMAND_LONG, MavMsg.commandLong(vehicle.sysId(), vehicle.compId() < 0 ? 1 : vehicle.compId(), command, confirmation, params));
    }

    /** COMMAND_LONG with up to 3 tries; returns a MAV_RESULT, or -1 if never acknowledged. */
    public int command(int command, float... params) {
        for (int attempt = 0; attempt < 3 && running; attempt++) {
            PendingAck pa = new PendingAck();
            pending.put(command, pa);
            try {
                if (!sendCommand(command, attempt, params)) {
                    return -1;
                }
                if (pa.latch.await(attempt == 0 ? 1500 : 1000, TimeUnit.MILLISECONDS)) {
                    return pa.result;
                }
                if (pa.result == MavMsg.MAV_RESULT_IN_PROGRESS && pa.latch.await(5000, TimeUnit.MILLISECONDS)) {
                    return pa.result;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return -1;
            } finally {
                pending.remove(command, pa);
            }
        }
        return -1;
    }

    public void sendManualControl(int x, int y, int z, int r) {
        send(MavMsg.MANUAL_CONTROL, MavMsg.manualControl(vehicle.sysId(), x, y, z, r, 0));
    }

    // ---- high-level actions (blocking, called from HTTP threads) ----

    public Result requireVehicle() {
        if (!vehicle.connected(System.currentTimeMillis())) {
            return new Result(false, link == null ? "Flight controller not connected (" + linkStateText() + ")" : "No heartbeat from the flight controller");
        }
        return null;
    }

    public Result setMode(String name) {
        Result r = requireVehicle();
        if (r != null) {
            return r;
        }
        MavModes.Profile p = vehicle.profile();
        long num = p.number(name);
        if (num < 0) {
            return new Result(false, "Unknown mode " + name + " for this " + p.kind.label);
        }
        String upper = p.name(num);
        if (vehicle.customMode() == num) {
            return new Result(true, "Already in " + upper);
        }
        int res = p.px4
                ? command(MavMsg.MAV_CMD_DO_SET_MODE, MavMsg.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED, (num >> 16) & 0xff, (num >> 24) & 0xff)
                : command(MavMsg.MAV_CMD_DO_SET_MODE, MavMsg.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED, num);
        if (res == MavMsg.MAV_RESULT_UNSUPPORTED || res == -1) {   // older firmware: plain SET_MODE
            send(MavMsg.SET_MODE, MavMsg.setMode(vehicle.sysId(), MavMsg.MAV_MODE_FLAG_CUSTOM_MODE_ENABLED, num));
        } else if (res != MavMsg.MAV_RESULT_ACCEPTED) {
            return new Result(false, "Mode " + upper + " " + MavMsg.resultName(res) + " (see flight controller messages)");
        }
        if (waitFor(new Check() {
            @Override
            public boolean ok() {
                return vehicle.customMode() == num;
            }
        }, 2500)) {
            return new Result(true, "Mode " + upper);
        }
        return new Result(false, "Flight controller did not switch to " + upper);
    }

    public Result arm(boolean arm) {
        Result r = requireVehicle();
        if (r != null) {
            return r;
        }
        if (vehicle.armed() == arm) {
            return new Result(true, arm ? "Already armed" : "Already disarmed");
        }
        int res = command(MavMsg.MAV_CMD_COMPONENT_ARM_DISARM, arm ? 1f : 0f, 0f);
        if (res != MavMsg.MAV_RESULT_ACCEPTED) {
            String why = res == -1 ? "no answer" : MavMsg.resultName(res);
            return new Result(false, (arm ? "Arming " : "Disarming ") + why
                    + (arm ? " (see flight controller messages for the reason)" : " (still flying? use Land, or the emergency stop)"));
        }
        if (waitFor(new Check() {
            @Override
            public boolean ok() {
                return vehicle.armed() == arm;
            }
        }, 3000)) {
            return new Result(true, arm ? "Armed" : "Disarmed");
        }
        return new Result(false, arm ? "Arming accepted but the vehicle is not armed" : "Still armed");
    }

    /** Emergency stop: force-disarms (motors stop immediately, even in the air). */
    public Result kill() {
        Result r = requireVehicle();
        if (r != null) {
            return r;
        }
        for (int i = 0; i < 3; i++) {
            sendCommand(MavMsg.MAV_CMD_COMPONENT_ARM_DISARM, i, 0f, MavMsg.FORCE_DISARM_MAGIC);
        }
        if (waitFor(new Check() {
            @Override
            public boolean ok() {
                return !vehicle.armed();
            }
        }, 2000)) {
            return new Result(true, "Motors stopped");
        }
        return new Result(false, "Emergency stop sent, but the vehicle still reports armed");
    }

    /** Copter take-off: switch to the guided mode, arm if needed, climb to altM. */
    public Result takeoff(double altM) {
        Result r = requireVehicle();
        if (r != null) {
            return r;
        }
        MavModes.Profile p = vehicle.profile();
        if (!p.canTakeoff) {
            return new Result(false, "Take-off is only for multicopters (" + p.kind.label + " connected)");
        }
        if (Double.isNaN(altM) || altM < 1 || altM > 120) {
            return new Result(false, "Take-off height must be 1-120 m");
        }
        if (vehicle.landedState() == 2) {
            return new Result(false, "Already flying");
        }
        if (!p.px4) {
            Result m = setMode(p.guidedMode);
            if (!m.ok) {
                return new Result(false, "Take-off: " + m.message + (vehicle.hasPositionFix() ? "" : " (needs a GPS fix)"));
            }
        }
        if (!vehicle.armed()) {
            Result a = arm(true);
            if (!a.ok) {
                return new Result(false, "Take-off: " + a.message);
            }
        }
        float alt = (float) altM;
        if (p.px4) {   // PX4 wants an altitude above mean sea level
            double msl = vehicle.altMsl();
            alt = Double.isNaN(msl) ? Float.NaN : (float) (msl + altM);
        }
        int res = command(MavMsg.MAV_CMD_NAV_TAKEOFF, 0, 0, 0, Float.NaN, Float.NaN, Float.NaN, alt);
        if (res != MavMsg.MAV_RESULT_ACCEPTED) {
            return new Result(false, "Take-off " + (res == -1 ? "not acknowledged" : MavMsg.resultName(res)));
        }
        return new Result(true, String.format(java.util.Locale.ROOT, "Taking off to %.0f m", altM));
    }

    public Result land() {
        Result r = requireVehicle();
        if (r != null) {
            return r;
        }
        String m = vehicle.profile().landMode;
        return m == null ? new Result(false, "No land mode for this " + vehicle.profile().kind.label) : setMode(m);
    }

    public Result returnHome() {
        Result r = requireVehicle();
        if (r != null) {
            return r;
        }
        return setMode(vehicle.profile().returnMode);
    }

    public Result hold() {
        Result r = requireVehicle();
        if (r != null) {
            return r;
        }
        MavModes.Profile p = vehicle.profile();
        return setMode(vehicle.hasPositionFix() ? p.holdMode : p.holdFallback);
    }

    private interface Check {
        boolean ok();
    }

    private boolean waitFor(Check c, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (c.ok()) {
                return true;
            }
            sleep(50);
        }
        return c.ok();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public String linkStateText() {
        String s = state;
        String e = lastError;
        return e != null && !"open".equals(s) ? s + ": " + e : s;
    }

    public Map<String, Object> linkJson() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("target", factory.describe());
        m.put("state", state);
        m.put("error", lastError);
        m.put("rx_packets", rxPackets);
        m.put("crc_errors", crcErrors);
        m.put("mavlink", encoder.isV1() ? 1 : 2);
        return m;
    }
}
