package com.robotnode.core.mavlink;

import com.robotnode.core.Commands;
import com.robotnode.core.NodeApi;

import java.util.LinkedHashMap;
import java.util.Map;

/** Glue between text commands / status JSON and FlightControl, shared by the app and the dev server. */
public final class FlightApi {
    private FlightApi() {
    }

    public static Map<String, Object> status(FlightControl fc, String lease) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("enabled", fc != null);
        if (fc == null) {
            return m;
        }
        long now = System.currentTimeMillis();
        m.put("link", fc.link().linkJson());
        m.put("vehicle", fc.link().vehicle().snapshot(now));
        m.put("control", fc.json(lease));
        return m;
    }

    public static NodeApi.Result run(FlightControl fc, Commands.Cmd cmd, String lease) {
        if (fc == null) {
            return new NodeApi.Result(false, "No flight controller link is configured (phone settings)");
        }
        FlightLink.Result r = fc.execute(lease, cmd.action, cmd.value, cmd.text);
        return new NodeApi.Result(r.ok, r.message);
    }
}
