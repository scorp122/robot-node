package com.robotnode.core;

import com.robotnode.core.mavlink.FlightControl;

import java.util.Map;

/** What the web server needs from the running node (camera + detection + flight link). */
public interface NodeApi {
    String nodeId();

    String version();

    /** Shared secret for the HTTP API; empty means no token is required. */
    String token();

    /** Full status for the web page (see WebApi for the layout). */
    Map<String, Object> status(String lease);

    /** Runs a text command (camera, detection or flight). */
    Result execute(String raw, String lease);

    /** Latest annotated JPEG frame. */
    LatestSlot<byte[]> frames();

    /** Flight control, or null when no flight controller link is configured. */
    FlightControl flight();

    /** A web file from the app's assets (e.g. "web/index.html"), or null. */
    byte[] asset(String path);

    boolean stopping();

    final class Result {
        public final boolean ok;
        public final String message;
        public final int httpCode;

        public Result(boolean ok, String message) {
            this(ok, message, ok ? 200 : 409);
        }

        public Result(boolean ok, String message, int httpCode) {
            this.ok = ok;
            this.message = message;
            this.httpCode = httpCode;
        }
    }
}
