package com.robotnode.core.mavlink;

import com.robotnode.core.link.NetLinks;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * End-to-end flight tests against ArduPilot SITL (the real autopilot code, simulated physics).
 * Usage: SitlTest ARDUPILOT_DIR WORK_DIR [copter|rover|all]
 * Build SITL first: ./waf configure --board sitl && ./waf copter rover  (see docs/simulator.md)
 */
public final class SitlTest {
    private static final List<String[]> RESULTS = new ArrayList<String[]>();

    static void check(String name, boolean ok, Object detail) {
        RESULTS.add(new String[]{name, ok ? "1" : "0"});
        System.out.println((ok ? "PASS " : "FAIL ") + name + (ok || detail == null ? "" : " -- " + detail));
    }

    interface Cond {
        boolean ok();
    }

    static boolean waitFor(Cond c, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (c.ok()) {
                return true;
            }
            Thread.sleep(100);
        }
        return c.ok();
    }

    /** Stands in for the web page: sends sticks + heartbeat 10x per second while running. */
    static final class Page extends Thread {
        final FlightControl ctl;
        volatile String lease;
        volatile float f;
        volatile float r;
        volatile float u;
        volatile float y;
        volatile boolean sticks;
        volatile boolean beating = true;
        volatile boolean alive = true;

        Page(FlightControl ctl) {
            this.ctl = ctl;
            setDaemon(true);
        }

        @Override
        public void run() {
            while (alive) {
                String l = lease;
                if (l != null && beating) {
                    ctl.rc(l, f, r, u, y, sticks);
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }

        void set(float f, float r, float u, float y) {
            this.f = f;
            this.r = r;
            this.u = u;
            this.y = y;
        }
    }

    static Process startSitl(String ap, File work, String vehicle, int instance) throws Exception {
        work.mkdirs();
        String bin = ap + "/build/sitl/bin/" + (vehicle.equals("copter") ? "arducopter" : "ardurover");
        String model = vehicle.equals("copter") ? "+" : "rover";
        String parm = ap + "/Tools/autotest/default_params/" + vehicle + ".parm";
        ProcessBuilder pb = new ProcessBuilder(bin, "--model", model, "--speedup", "2", "--defaults", parm,
                "--home", "40.1800,44.5100,1000,0", "-w", "-I" + instance);
        pb.directory(work);
        pb.redirectErrorStream(true);
        pb.redirectOutput(new File(work, "sitl.log"));
        return pb.start();
    }

    static double num(Map<String, Object> m, String... path) {
        Object o = m;
        for (String p : path) {
            if (!(o instanceof Map)) {
                return Double.NaN;
            }
            o = ((Map<?, ?>) o).get(p);
        }
        return o instanceof Number ? ((Number) o).doubleValue() : Double.NaN;
    }

    static Map<String, Object> snap(FlightLink link) {
        return link.vehicle().snapshot(System.currentTimeMillis());
    }

    static void dumpMessages(FlightLink link, int last) {
        List<Map<String, Object>> msgs = link.vehicle().messagesAfter(0);
        for (int i = Math.max(0, msgs.size() - last); i < msgs.size(); i++) {
            Map<String, Object> m = msgs.get(i);
            System.out.println("     msg[" + m.get("src") + "/" + m.get("sev") + "] " + m.get("text"));
        }
    }

    // ------------------------------------------------------------------ copter
    static void copter(String ap, File work) throws Exception {
        Process sitl = startSitl(ap, new File(work, "copter"), "copter", 0);
        final FlightLink link = new FlightLink(NetLinks.tcp("127.0.0.1", 5760));
        final FlightControl ctl = new FlightControl(link);
        Page page = new Page(ctl);
        try {
            link.start();
            ctl.start();
            page.start();
            final Vehicle v = link.vehicle();
            check("copter: heartbeat + vehicle class", waitFor(new Cond() {
                public boolean ok() {
                    return v.connected(System.currentTimeMillis()) && v.profile().kind == MavModes.Kind.COPTER;
                }
            }, 30000), link.linkStateText());
            check("copter: starts in STABILIZE", "STABILIZE".equals(v.mode()), v.mode());
            check("copter: telemetry streaming (attitude)", waitFor(new Cond() {
                public boolean ok() {
                    return v.attitudeAge(System.currentTimeMillis()) < 1000;
                }
            }, 10000), null);
            check("copter: GPS fix and home position", waitFor(new Cond() {
                public boolean ok() {
                    return v.hasPositionFix() && v.homeKnown();
                }
            }, 90000), snap(link).get("gps"));

            FlightControl.LeaseState lease = ctl.take("test page", false);
            check("copter: take control", lease.ok, lease.message);
            page.lease = lease.lease;
            FlightControl.LeaseState other = ctl.take("second page", false);
            check("copter: second station refused while controlled", !other.ok, other.message);
            FlightLink.Result denied = ctl.execute("bogus", "arm", Double.NaN, null);
            check("copter: commands without the lease refused", !denied.ok, denied.message);

            // take off (retry while the EKF settles: pre-arm checks fail at first)
            FlightLink.Result to = null;
            long end = System.currentTimeMillis() + 120000;
            while (System.currentTimeMillis() < end) {
                to = ctl.execute(lease.lease, "takeoff", 5, null);
                if (to.ok) {
                    break;
                }
                Thread.sleep(3000);
            }
            check("copter: take-off accepted (GUIDED + arm + takeoff)", to != null && to.ok, to == null ? null : to.message);
            if (to == null || !to.ok) {
                dumpMessages(link, 10);
                return;
            }
            final double[] home = {num(snap(link), "pos", "lat"), num(snap(link), "pos", "lon")};
            check("copter: climbs to 5 m", waitFor(new Cond() {
                public boolean ok() {
                    return num(snap(link), "pos", "alt") > 4.5;
                }
            }, 40000), snap(link).get("pos"));
            Object landed = snap(link).get("landed");
            check("copter: armed + flying reported", v.armed() && ("in_air".equals(landed) || "taking_off".equals(landed)), landed);

            FlightLink.Result loiter = ctl.execute(lease.lease, "mode", Double.NaN, "LOITER");
            check("copter: switch to LOITER", loiter.ok && "LOITER".equals(v.mode()), loiter.message);
            check("copter: sticks allowed in LOITER", Boolean.TRUE.equals(snap(link).get("sticks_ok")), null);

            // fly forward with the right stick
            page.sticks = true;
            page.set(0.7f, 0, 0, 0);
            final double[] maxSpeed = {0};
            waitFor(new Cond() {
                public boolean ok() {
                    maxSpeed[0] = Math.max(maxSpeed[0], num(snap(link), "ground_speed"));
                    return false;
                }
            }, 5000);
            double moved = Vehicle.distanceM(home[0], home[1], num(snap(link), "pos", "lat"), num(snap(link), "pos", "lon"));
            check("copter: forward stick moves it (speed > 2 m/s, > 5 m)", maxSpeed[0] > 2 && moved > 5,
                    "max " + maxSpeed[0] + " m/s, moved " + moved + " m");
            double headingDeg = num(snap(link), "heading");
            double north = (num(snap(link), "pos", "lat") - home[0]) * 111000;
            check("copter: forward = nose direction (north at heading ~0)", north > 3, "north " + north + " m, heading " + headingDeg);
            page.set(0, 0, 0, 0);
            check("copter: centred sticks stop it", waitFor(new Cond() {
                public boolean ok() {
                    return num(snap(link), "ground_speed") < 0.6;
                }
            }, 10000), snap(link).get("ground_speed"));
            final double alt0 = num(snap(link), "pos", "alt");
            page.set(0, 0, 0.8f, 0);
            check("copter: throttle stick up climbs", waitFor(new Cond() {
                public boolean ok() {
                    return num(snap(link), "pos", "alt") > alt0 + 1.5;
                }
            }, 8000), alt0 + " -> " + num(snap(link), "pos", "alt"));
            page.set(0, 0, 0, 0.6f);
            final double yaw0 = num(snap(link), "heading");
            check("copter: yaw stick turns", waitFor(new Cond() {
                public boolean ok() {
                    double d = Math.abs(num(snap(link), "heading") - yaw0);
                    return Math.min(d, 360 - d) > 20;
                }
            }, 8000), yaw0 + " -> " + num(snap(link), "heading"));
            page.set(0, 0, 0, 0);

            // stick override released outside stick modes
            FlightLink.Result guided = ctl.execute(lease.lease, "mode", Double.NaN, "GUIDED");
            Thread.sleep(500);
            check("copter: GUIDED stops stick sending (override released)", guided.ok
                    && Boolean.FALSE.equals(ctl.json(lease.lease).get("sending_sticks")), ctl.json(lease.lease));
            final double altG = num(snap(link), "pos", "alt");
            Thread.sleep(3000);
            check("copter: hovers in GUIDED after release (alt steady)", Math.abs(num(snap(link), "pos", "alt") - altG) < 1.0,
                    altG + " -> " + num(snap(link), "pos", "alt"));

            // HOLD button
            FlightLink.Result hold = ctl.execute(lease.lease, "hold", Double.NaN, null);
            check("copter: HOLD -> BRAKE", hold.ok && "BRAKE".equals(v.mode()), hold.message + " / " + v.mode());

            // release control while flying -> holds position by itself
            ctl.execute(lease.lease, "mode", Double.NaN, "LOITER");
            FlightControl.LeaseState rel = ctl.release(lease.lease);
            page.lease = null;
            check("copter: release while flying -> BRAKE (holds position without a pilot)", rel.ok && waitFor(new Cond() {
                public boolean ok() {
                    return "BRAKE".equals(v.mode());
                }
            }, 5000), v.mode());

            // link-loss failsafe: page stops beating -> RTL
            lease = ctl.take("test page", false);
            page.lease = lease.lease;
            ctl.execute(lease.lease, "failsafe", 3, "AUTO");
            ctl.execute(lease.lease, "mode", Double.NaN, "LOITER");
            page.sticks = true;
            Thread.sleep(1000);
            long lostAt = System.currentTimeMillis();
            page.beating = false;
            boolean rtl = waitFor(new Cond() {
                public boolean ok() {
                    return "RTL".equals(v.mode());
                }
            }, 8000);
            long took = System.currentTimeMillis() - lostAt;
            check("copter: lost page for 3 s -> RTL", rtl && took >= 2900 && took < 6500, took + " ms, mode " + v.mode());
            check("copter: control released after failsafe", Boolean.FALSE.equals(ctl.json(null).get("held")), ctl.json(null));
            check("copter: RTL brings it home, lands and disarms", waitFor(new Cond() {
                public boolean ok() {
                    return !v.armed();
                }
            }, 150000), snap(link).get("pos") + " home dist " + num(snap(link), "home", "dist"));
            check("copter: landed near home (< 3 m)", num(snap(link), "home", "dist") < 3, num(snap(link), "home", "dist"));

            // LAND button
            page.beating = true;
            page.sticks = false;
            lease = ctl.take("test page", false);
            page.lease = lease.lease;
            to = ctl.execute(lease.lease, "takeoff", 4, null);
            boolean up = to.ok && waitFor(new Cond() {
                public boolean ok() {
                    return num(snap(link), "pos", "alt") > 3.5;
                }
            }, 40000);
            FlightLink.Result land = ctl.execute(lease.lease, "land", Double.NaN, null);
            check("copter: LAND lands and disarms", up && land.ok && waitFor(new Cond() {
                public boolean ok() {
                    return !v.armed();
                }
            }, 60000), to.message + " / " + land.message);

            // emergency stop
            to = ctl.execute(lease.lease, "takeoff", 5, null);
            up = to.ok && waitFor(new Cond() {
                public boolean ok() {
                    return num(snap(link), "pos", "alt") > 3;
                }
            }, 40000);
            FlightLink.Result unconfirmed = ctl.execute(lease.lease, "kill", 0, null);
            check("copter: emergency stop needs confirmation", !unconfirmed.ok && v.armed(), unconfirmed.message);
            FlightLink.Result kill = ctl.execute(lease.lease, "kill", 1, null);
            check("copter: emergency stop disarms in the air", up && kill.ok && !v.armed(), kill.message);
            FlightLink.Result disarmed = ctl.execute(lease.lease, "disarm", Double.NaN, null);
            check("copter: disarm when already disarmed is harmless", disarmed.ok, disarmed.message);
            dumpMessages(link, 12);
        } finally {
            page.alive = false;
            ctl.stop();
            link.stop();
            sitl.destroy();
            sitl.waitFor();
        }
    }

    // ------------------------------------------------------------------ rover
    static void rover(String ap, File work) throws Exception {
        Process sitl = startSitl(ap, new File(work, "rover"), "rover", 1);
        final FlightLink link = new FlightLink(NetLinks.tcp("127.0.0.1", 5770));
        final FlightControl ctl = new FlightControl(link);
        Page page = new Page(ctl);
        try {
            link.start();
            ctl.start();
            page.start();
            final Vehicle v = link.vehicle();
            check("rover: heartbeat + vehicle class", waitFor(new Cond() {
                public boolean ok() {
                    return v.connected(System.currentTimeMillis()) && v.profile().kind == MavModes.Kind.ROVER;
                }
            }, 30000), link.linkStateText());
            check("rover: GPS fix and home", waitFor(new Cond() {
                public boolean ok() {
                    return v.hasPositionFix() && v.homeKnown();
                }
            }, 90000), snap(link).get("gps"));
            // let the EKF settle on GPS before driving (speed estimates jump around until then)
            waitFor(new Cond() {
                public boolean ok() {
                    for (Map<String, Object> m : v.messagesAfter(0)) {
                        if (String.valueOf(m.get("text")).contains("is using GPS")) {
                            return true;
                        }
                    }
                    return false;
                }
            }, 60000);
            Thread.sleep(8000);
            FlightControl.LeaseState lease = ctl.take("test page", false);
            page.lease = lease.lease;
            FlightLink.Result manual = ctl.execute(lease.lease, "mode", Double.NaN, "MANUAL");
            check("rover: MANUAL mode", manual.ok, manual.message);
            FlightLink.Result arm = null;
            long end = System.currentTimeMillis() + 90000;
            while (System.currentTimeMillis() < end) {
                arm = ctl.execute(lease.lease, "arm", Double.NaN, null);
                if (arm.ok) {
                    break;
                }
                Thread.sleep(3000);
            }
            check("rover: arms", arm != null && arm.ok, arm == null ? null : arm.message);
            if (arm == null || !arm.ok) {
                dumpMessages(link, 10);
                return;
            }
            page.sticks = true;
            page.set(0.6f, 0, 0, 0);
            check("rover: throttle stick drives forward", waitFor(new Cond() {
                public boolean ok() {
                    return num(snap(link), "ground_speed") > 1.0;
                }
            }, 8000), snap(link).get("ground_speed"));
            Thread.sleep(3000);
            final double h0 = num(snap(link), "heading");
            page.set(0.6f, 0.8f, 0, 0);
            check("rover: steering stick turns", waitFor(new Cond() {
                public boolean ok() {
                    double d = Math.abs(num(snap(link), "heading") - h0);
                    return Math.min(d, 360 - d) > 30;
                }
            }, 8000), h0 + " -> " + num(snap(link), "heading"));
            page.set(0, 0, 0, 0);
            check("rover: centred sticks stop it", waitFor(new Cond() {
                public boolean ok() {
                    return num(snap(link), "ground_speed") < 0.3;
                }
            }, 12000), snap(link).get("ground_speed"));
            page.set(0.6f, 0, 0, 0);
            Thread.sleep(3000);
            FlightLink.Result hold = ctl.execute(lease.lease, "hold", Double.NaN, null);
            check("rover: HOLD stops it", hold.ok && "HOLD".equals(v.mode()) && waitFor(new Cond() {
                public boolean ok() {
                    return num(snap(link), "ground_speed") < 0.3;
                }
            }, 8000), hold.message);
            page.set(0, 0, 0, 0);
            final double away = num(snap(link), "home", "dist");
            FlightLink.Result rtl = ctl.execute(lease.lease, "rtl", Double.NaN, null);
            check("rover: RTL drives back home", rtl.ok && away > 5 && waitFor(new Cond() {
                public boolean ok() {
                    return num(snap(link), "home", "dist") < 3;
                }
            }, 60000), away + " -> " + num(snap(link), "home", "dist"));
            ctl.execute(lease.lease, "hold", Double.NaN, null);
            FlightLink.Result disarm = ctl.execute(lease.lease, "disarm", Double.NaN, null);
            check("rover: disarms", disarm.ok && !v.armed(), disarm.message);
            dumpMessages(link, 8);
        } finally {
            page.alive = false;
            ctl.stop();
            link.stop();
            sitl.destroy();
            sitl.waitFor();
        }
    }

    public static void main(String[] args) throws Exception {
        String ap = args[0];
        File work = new File(args[1]);
        String which = args.length > 2 ? args[2] : "all";
        if (which.equals("all") || which.equals("copter")) {
            copter(ap, work);
        }
        if (which.equals("all") || which.equals("rover")) {
            rover(ap, work);
        }
        int failed = 0;
        StringBuilder names = new StringBuilder();
        for (String[] r : RESULTS) {
            if (r[1].equals("0")) {
                failed++;
                names.append(names.length() > 0 ? ", " : "").append(r[0]);
            }
        }
        System.out.println("RESULT: " + (RESULTS.size() - failed) + "/" + RESULTS.size() + " passed" + (failed > 0 ? "; FAILED: " + names : ""));
        System.exit(failed > 0 ? 1 : 0);
    }
}
