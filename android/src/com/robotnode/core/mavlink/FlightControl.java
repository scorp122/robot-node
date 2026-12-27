package com.robotnode.core.mavlink;

import com.robotnode.core.Logs;

import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The safety layer between web ground stations and the flight controller.
 *
 * <ul>
 * <li>One station at a time holds control (a "lease"); flight commands from others are refused.</li>
 * <li>The controlling page sends its sticks ~10 times a second; that doubles as a heartbeat.
 *     After 0.6 s without one the sticks go neutral; after the failsafe time (default 5 s) with the
 *     vehicle armed, the failsafe action runs (return home, land or hold) and control is released.</li>
 * <li>Sticks are only sent in modes where centred sticks mean "stay put" (e.g. LOITER, ALT_HOLD,
 *     MANUAL for rovers), never in raw-throttle modes. When sticks stop, the override is released
 *     at once instead of leaving the last values active.</li>
 * </ul>
 */
public final class FlightControl {
    private static final String TAG = "control";
    public static final long STICK_STALE_MS = 600;
    private static final int RELEASE = Short.MAX_VALUE;   // MANUAL_CONTROL "axis not used": drops the override

    private final FlightLink link;
    private final Object lock = new Object();
    private final SecureRandom random = new SecureRandom();
    private String lease;
    private String owner;
    private long lastBeat;
    private float fwd;
    private float right;
    private float up;
    private float yaw;
    private boolean sticksOn;
    private volatile int failsafeSeconds = 5;
    private volatile String failsafeAction = "AUTO";
    private volatile boolean running;
    private volatile boolean sendingSticks;
    private Thread loop;

    public FlightControl(FlightLink link) {
        this.link = link;
    }

    public FlightLink link() {
        return link;
    }

    public void start() {
        synchronized (lock) {
            if (running) {
                return;
            }
            running = true;
        }
        loop = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        tick(System.currentTimeMillis());
                    } catch (RuntimeException e) {
                        Logs.e(TAG, "control tick", e);
                    }
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "flight-control");
        loop.setDaemon(true);
        loop.start();
    }

    public void stop() {
        running = false;
        Thread t = loop;
        if (t != null) {
            t.interrupt();
            try {
                t.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ---- leases ----

    /** Result of take/rc calls. */
    public static final class LeaseState {
        public final boolean ok;
        public final String lease;
        public final String message;

        LeaseState(boolean ok, String lease, String message) {
            this.ok = ok;
            this.lease = lease;
            this.message = message;
        }
    }

    public LeaseState take(String who, boolean force) {
        long now = System.currentTimeMillis();
        synchronized (lock) {
            boolean expired = lease != null && now - lastBeat > failsafeSeconds * 1000L;
            if (lease != null && !expired && !force) {
                return new LeaseState(false, null, "Controlled by " + owner + ". Take over to control from here.");
            }
            String previous = owner;
            lease = Long.toHexString(random.nextLong()) + Long.toHexString(random.nextLong());
            owner = who == null || who.trim().isEmpty() ? "a ground station" : who.trim();
            lastBeat = now;
            sticksOn = false;
            fwd = right = up = yaw = 0f;
            if (previous != null && !expired) {
                link.vehicle().note(4, "Control taken over by " + owner + " (was " + previous + ")", now);
            } else {
                link.vehicle().note(6, "Control: " + owner, now);
            }
            return new LeaseState(true, lease, "You have control");
        }
    }

    public LeaseState release(String token) {
        boolean armed;
        synchronized (lock) {
            if (lease == null || !lease.equals(token)) {
                return new LeaseState(false, null, "Not in control");
            }
            lease = null;
            owner = null;
            sticksOn = false;
            armed = link.vehicle().armed();
        }
        link.vehicle().note(6, "Control released", System.currentTimeMillis());
        if (armed) {   // nobody is flying it now: hold position rather than rely on RC override timeouts
            runAsync(new Runnable() {
                @Override
                public void run() {
                    Vehicle v = link.vehicle();
                    // a copter with no position fix can't hold by itself without a pilot: land it
                    boolean land = v.profile().kind == MavModes.Kind.COPTER && !v.hasPositionFix();
                    FlightLink.Result r = land ? link.land() : link.hold();
                    v.note(r.ok ? 5 : 3, "After release: " + r.message, System.currentTimeMillis());
                }
            });
        }
        return new LeaseState(true, null, "Control released");
    }

    /** Stick update from the controlling page; also its heartbeat. Values are -1..1. */
    public LeaseState rc(String token, float fwd, float right, float up, float yaw, boolean sticks) {
        synchronized (lock) {
            if (lease == null || !lease.equals(token)) {
                return new LeaseState(false, null, lease == null ? "Not in control" : "Controlled by " + owner);
            }
            lastBeat = System.currentTimeMillis();
            this.fwd = finite(fwd);
            this.right = finite(right);
            this.up = finite(up);
            this.yaw = finite(yaw);
            this.sticksOn = sticks;
            return new LeaseState(true, lease, "ok");
        }
    }

    private static float finite(float v) {
        return Float.isNaN(v) || Float.isInfinite(v) ? 0f : Math.max(-1f, Math.min(1f, v));
    }

    /** Null if the caller may send flight commands, else the reason it may not. */
    public String checkLease(String token) {
        synchronized (lock) {
            if (lease == null || lease.equals(token)) {
                return null;
            }
            return "Controlled by " + owner + ". Take control first.";
        }
    }

    public void setFailsafe(String action, int seconds) {
        if (action != null) {
            String a = action.trim().toUpperCase(Locale.ROOT);
            if (a.equals("AUTO") || a.equals("RTL") || a.equals("LAND") || a.equals("HOLD") || a.equals("NONE")) {
                failsafeAction = a;
            }
        }
        if (seconds >= 2 && seconds <= 60) {
            failsafeSeconds = seconds;
        }
    }

    public String failsafeAction() {
        return failsafeAction;
    }

    public int failsafeSeconds() {
        return failsafeSeconds;
    }

    // ---- the 10 Hz loop ----

    void tick(long now) {
        Vehicle v = link.vehicle();
        boolean failsafe = false;
        boolean send = false;
        float f = 0;
        float r = 0;
        float u = 0;
        float y = 0;
        String lostOwner = null;
        synchronized (lock) {
            if (lease != null) {
                long age = now - lastBeat;
                if (age > failsafeSeconds * 1000L) {
                    lostOwner = owner;
                    failsafe = v.armed();
                    lease = null;
                    owner = null;
                    sticksOn = false;
                } else if (sticksOn) {
                    send = true;
                    if (age <= STICK_STALE_MS) {
                        f = fwd;
                        r = right;
                        u = up;
                        y = yaw;
                    }
                }
            }
        }
        boolean allowed = send && v.connected(now) && v.profile().sticksAllowed(v.mode());
        if (allowed) {
            int[] mc = MavModes.manualControl(v.profile(), f, r, u, y);
            link.sendManualControl(mc[0], mc[1], mc[2], mc[3]);
            sendingSticks = true;
        } else if (sendingSticks) {
            sendingSticks = false;
            for (int i = 0; i < 3; i++) {
                link.sendManualControl(RELEASE, RELEASE, RELEASE, RELEASE);
            }
        }
        if (lostOwner != null) {
            if (failsafe) {
                runFailsafe(lostOwner);
            } else {
                v.note(5, "Control released: no contact with " + lostOwner + " for " + failsafeSeconds + " s", now);
            }
        }
    }

    private void runFailsafe(String who) {
        final String action = resolveFailsafe();
        final Vehicle v = link.vehicle();
        v.note(2, "Lost contact with " + who + " for " + failsafeSeconds + " s: " + (action.equals("NONE") ? "no failsafe action set" : action), System.currentTimeMillis());
        if (action.equals("NONE")) {
            return;
        }
        runAsync(new Runnable() {
            @Override
            public void run() {
                FlightLink.Result r = action.equals("LAND") ? link.land() : action.equals("HOLD") ? link.hold() : link.returnHome();
                v.note(r.ok ? 4 : 2, "Failsafe: " + r.message, System.currentTimeMillis());
            }
        });
    }

    private String resolveFailsafe() {
        String a = failsafeAction;
        if (!a.equals("AUTO")) {
            return a;
        }
        Vehicle v = link.vehicle();
        MavModes.Kind k = v.profile().kind;
        if (k == MavModes.Kind.ROVER || k == MavModes.Kind.BOAT) {
            return "HOLD";
        }
        if (k == MavModes.Kind.COPTER && !(v.hasPositionFix() && v.homeKnown())) {
            return "LAND";   // no way home without position
        }
        return "RTL";
    }

    private static void runAsync(Runnable r) {
        Thread t = new Thread(r, "flight-action");
        t.setDaemon(true);
        t.start();
    }

    // ---- flight commands ----

    /** Runs a flight action ("arm", "disarm", "takeoff", "land", "rtl", "hold", "mode", "kill"). */
    public FlightLink.Result execute(String token, String action, double value, String text) {
        // anyone on an authorised page may stop the motors in an emergency; everything else needs control
        String denied = "kill".equals(action) ? null : checkLease(token);
        if (denied != null) {
            return new FlightLink.Result(false, denied);
        }
        if ("arm".equals(action)) {
            return link.arm(true);
        } else if ("disarm".equals(action)) {
            return link.arm(false);
        } else if ("takeoff".equals(action)) {
            return link.takeoff(Double.isNaN(value) ? 3.0 : value);
        } else if ("land".equals(action)) {
            return link.land();
        } else if ("rtl".equals(action)) {
            return link.returnHome();
        } else if ("hold".equals(action)) {
            return link.hold();
        } else if ("mode".equals(action)) {
            return link.setMode(text);
        } else if ("kill".equals(action)) {
            if (value < 1) {
                return new FlightLink.Result(false, "Emergency stop needs confirmation: send KILL_CONFIRM");
            }
            link.vehicle().note(1, "EMERGENCY STOP requested", System.currentTimeMillis());
            return link.kill();
        } else if ("failsafe".equals(action)) {
            setFailsafe(text, Double.isNaN(value) ? -1 : (int) value);
            return new FlightLink.Result(true, "Failsafe: " + failsafeAction + " after " + failsafeSeconds + " s without contact");
        } else if ("fc_reconnect".equals(action)) {
            link.reconnect();
            return new FlightLink.Result(true, "Reconnecting to the flight controller");
        }
        return new FlightLink.Result(false, "Unknown flight action " + action);
    }

    public Map<String, Object> json(String token) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        long now = System.currentTimeMillis();
        synchronized (lock) {
            m.put("held", lease != null);
            m.put("owner", owner);
            m.put("mine", lease != null && lease.equals(token));
            m.put("beat_age_ms", lease != null ? now - lastBeat : -1);
            m.put("sticks", sticksOn);
        }
        m.put("sending_sticks", sendingSticks);
        m.put("failsafe_action", failsafeAction);
        m.put("failsafe_resolved", resolveFailsafe());
        m.put("failsafe_seconds", failsafeSeconds);
        return m;
    }
}
