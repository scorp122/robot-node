package com.robotnode.core.http;

import com.robotnode.core.Json;
import com.robotnode.core.LatestSlot;
import com.robotnode.core.NodeApi;
import com.robotnode.core.mavlink.FlightControl;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * HTTP routes of the robot phone. The web ground station (assets/web) is served from "/".
 *
 * <pre>
 * GET  /                 web ground station (no token needed for the page itself)
 * GET  /health           {"ok":true,...}, no token
 * GET  /api/status       full status JSON
 * GET  /api/events       the same status as server-sent events, 4 per second
 * POST /api/cmd          body: a text command (see Commands.HELP); header X-Lease for flight commands
 * POST /api/control      form: action=take|release|rc, lease, who, force, f, r, u, y, sticks
 * GET  /stream.mjpg      live annotated video (MJPEG)
 * GET  /snapshot.jpg     latest frame
 * GET|POST /cmd, GET /status   same as above, for ground_station.py and scripts
 * </pre>
 * Token (when set): X-Auth-Token header, "Authorization: Bearer", or ?token=.
 */
public final class WebApi implements HttpServer.Handler {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_SSE = 4;
    private final NodeApi node;
    private final int maxViewers;
    private final AtomicInteger viewers = new AtomicInteger();
    private final AtomicInteger sse = new AtomicInteger();

    public WebApi(NodeApi node, int maxViewers) {
        this.node = node;
        this.maxViewers = maxViewers;
    }

    public int viewers() {
        return viewers.get();
    }

    public int eventClients() {
        return sse.get();
    }

    @Override
    public void handle(HttpServer.Request req, HttpServer.Response res) throws IOException {
        String p = req.path;
        boolean get = req.method.equals("GET") || req.method.equals("HEAD");
        boolean post = req.method.equals("POST");
        if (get && (p.equals("/") || p.equals("/index.html"))) {
            asset(res, "web/index.html", "text/html; charset=utf-8");
            return;
        }
        if (get && p.equals("/favicon.ico")) {
            asset(res, "web/icon.svg", "image/svg+xml");
            return;
        }
        String type = get ? staticType(p) : null;
        if (type != null) {   // other files of the web page (scripts, styles, fonts, icon)
            asset(res, "web" + p, type);
            return;
        }
        if (get && p.equals("/health")) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("ok", true);
            m.put("node_id", node.nodeId());
            m.put("version", node.version());
            m.put("token_required", !node.token().isEmpty());
            res.json(200, Json.write(m));
            return;
        }
        if (!authorized(req)) {
            res.json(401, "{\"ok\":false,\"message\":\"wrong or missing token\",\"token_required\":true}");
            return;
        }
        String lease = req.header("x-lease");
        if (lease == null) {
            lease = req.param("lease");
        }
        if (get && (p.equals("/api/status") || p.equals("/status"))) {
            res.json(200, Json.write(node.status(lease)));
        } else if (get && p.equals("/api/events")) {
            events(res, lease);
        } else if ((post || get) && (p.equals("/api/cmd") || p.equals("/cmd"))) {
            String raw = req.param("c");
            if (raw == null && post && req.body.length > 0 && !isForm(req)) {
                raw = req.bodyText();
            }
            if (raw == null || raw.trim().isEmpty()) {
                res.json(400, "{\"ok\":false,\"message\":\"no command (POST the command text, or ?c=...)\"}");
                return;
            }
            NodeApi.Result r = node.execute(raw.trim(), lease);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("ok", r.ok);
            m.put("command", raw.trim());
            m.put("message", r.message);
            res.json(r.httpCode, Json.write(m));
        } else if (post && p.equals("/api/control")) {
            control(req, res, lease);
        } else if (get && p.equals("/stream.mjpg")) {
            mjpeg(res);
        } else if (get && p.equals("/snapshot.jpg")) {
            LatestSlot.Entry<byte[]> e = node.frames().peek();
            if (e == null) {
                res.json(503, "{\"ok\":false,\"message\":\"no frame yet\"}");
            } else {
                res.send(200, "image/jpeg", e.item);
            }
        } else if (!get && !post) {
            res.json(405, "{\"ok\":false,\"message\":\"method not allowed\"}");
        } else {
            res.json(404, "{\"ok\":false,\"message\":\"not found\"}");
        }
    }

    /** Content type for a static web file path, or null if the path is not one. */
    static String staticType(String p) {
        if (!p.matches("/[A-Za-z0-9_\\-]+(/[A-Za-z0-9_\\-]+)*\\.[a-z0-9]+") || p.startsWith("/api/")) {
            return null;
        }
        if (p.endsWith(".js")) {
            return "text/javascript; charset=utf-8";
        } else if (p.endsWith(".css")) {
            return "text/css; charset=utf-8";
        } else if (p.endsWith(".svg")) {
            return "image/svg+xml";
        } else if (p.endsWith(".woff2")) {
            return "font/woff2";
        } else if (p.endsWith(".png")) {
            return "image/png";
        } else if (p.endsWith(".txt")) {
            return "text/plain; charset=utf-8";
        } else if (p.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        return null;
    }

    private static boolean isForm(HttpServer.Request req) {
        String ct = req.header("content-type");
        return ct != null && ct.startsWith("application/x-www-form-urlencoded");
    }

    private void asset(HttpServer.Response res, String path, String type) throws IOException {
        byte[] b = node.asset(path);
        if (b == null) {
            res.json(404, "{\"ok\":false,\"message\":\"missing " + path + "\"}");
        } else {
            res.send(200, type, b);
        }
    }

    private boolean authorized(HttpServer.Request req) {
        String token = node.token();
        if (token == null || token.isEmpty()) {
            return true;
        }
        String given = req.header("x-auth-token");
        if (given == null) {
            String auth = req.header("authorization");
            if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
                given = auth.substring(7).trim();
            }
        }
        if (given == null) {
            given = req.query.get("token");
        }
        return given != null && MessageDigest.isEqual(given.getBytes(UTF8), token.getBytes(UTF8));
    }

    private void control(HttpServer.Request req, HttpServer.Response res, String lease) throws IOException {
        FlightControl fc = node.flight();
        if (fc == null) {
            res.json(409, "{\"ok\":false,\"message\":\"No flight controller link is configured on the phone\"}");
            return;
        }
        String action = req.param("action");
        FlightControl.LeaseState st;
        if ("take".equals(action)) {
            st = fc.take(req.param("who"), "1".equals(req.param("force")));
        } else if ("release".equals(action)) {
            st = fc.release(lease);
        } else if ("rc".equals(action)) {
            st = fc.rc(lease, f(req.param("f")), f(req.param("r")), f(req.param("u")), f(req.param("y")), "1".equals(req.param("sticks")));
        } else {
            res.json(400, "{\"ok\":false,\"message\":\"action must be take, release or rc\"}");
            return;
        }
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ok", st.ok);
        m.put("message", st.message);
        m.put("lease", st.ok ? st.lease : null);
        m.put("control", fc.json(st.ok && st.lease != null ? st.lease : lease));
        res.json(st.ok ? 200 : 409, Json.write(m));
    }

    private static float f(String s) {
        if (s == null) {
            return 0f;
        }
        try {
            return Float.parseFloat(s);
        } catch (NumberFormatException e) {
            return 0f;
        }
    }

    private void events(HttpServer.Response res, String lease) throws IOException {
        if (sse.incrementAndGet() > MAX_SSE) {
            sse.decrementAndGet();
            res.json(503, "{\"ok\":false,\"message\":\"too many open pages\"}");
            return;
        }
        try {
            OutputStream out = res.stream("text/event-stream; charset=utf-8");
            out.write("retry: 2000\n\n".getBytes(UTF8));
            while (!node.stopping()) {
                out.write(("data: " + Json.write(node.status(lease)) + "\n\n").getBytes(UTF8));
                out.flush();
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    return;
                }
            }
        } finally {
            sse.decrementAndGet();
        }
    }

    private void mjpeg(HttpServer.Response res) throws IOException {
        if (viewers.incrementAndGet() > maxViewers) {
            viewers.decrementAndGet();
            res.json(503, "{\"ok\":false,\"message\":\"too many video viewers\"}");
            return;
        }
        try {
            OutputStream out = res.stream("multipart/x-mixed-replace; boundary=frame");
            long seq = 0;
            while (!node.stopping()) {
                LatestSlot.Entry<byte[]> e;
                try {
                    e = node.frames().awaitNewer(seq, 2000);
                } catch (InterruptedException ex) {
                    return;
                }
                if (e == null) {
                    continue;
                }
                seq = e.seq;
                out.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + e.item.length + "\r\n\r\n").getBytes(UTF8));
                out.write(e.item);
                out.write("\r\n".getBytes(UTF8));
                out.flush();
            }
        } finally {
            viewers.decrementAndGet();
        }
    }
}
