package com.robotnode.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.Locale;

/** Everything the phone screen lets you change, stored in SharedPreferences. */
public final class Settings {
    private static final String PREFS = "robotnode";

    public String nodeId = defaultName();
    public String token = "";
    public int port = 8765;
    // camera + detection
    public double fps = 15;
    public int streamWidth = 640;
    public int jpegQuality = 70;
    public float conf = 0.35f;
    public float iou = 0.45f;
    public int maxDet = 50;
    public int threads = 4;
    public boolean fp16 = false;
    public boolean detection = true;
    public int captureWidth = 1280;
    public int captureHeight = 720;
    /** Extra rotation for how the phone is mounted (0, 90, 180, 270). */
    public int mount = 0;
    public int startCamera = 0;
    public double maxDuty = 0.8;
    public boolean allowRemoteShutdown = false;
    // flight controller link
    /** none, usb, udp or tcp. */
    public String fcLink = "usb";
    public int fcBaud = 57600;
    public int fcUdpPort = 14550;
    public String fcHost = "";
    public int fcTcpPort = 5760;
    public String failsafeAction = "AUTO";
    public int failsafeSeconds = 5;

    static String defaultName() {
        String m = Build.MODEL == null ? "robot" : Build.MODEL;
        String s = m.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-+|-+$)", "");
        return s.isEmpty() ? "robot" : s;
    }

    public static Settings load(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Settings s = new Settings();
        s.nodeId = p.getString("nodeId", s.nodeId);
        s.token = p.getString("token", s.token);
        s.port = p.getInt("port", s.port);
        s.fps = p.getFloat("fps", (float) s.fps);
        s.streamWidth = p.getInt("streamWidth", s.streamWidth);
        s.jpegQuality = p.getInt("jpegQuality", s.jpegQuality);
        s.conf = p.getFloat("conf", s.conf);
        s.iou = p.getFloat("iou", s.iou);
        s.maxDet = p.getInt("maxDet", s.maxDet);
        s.threads = p.getInt("threads", s.threads);
        s.fp16 = p.getBoolean("fp16", s.fp16);
        s.detection = p.getBoolean("detection", s.detection);
        s.captureWidth = p.getInt("captureWidth", s.captureWidth);
        s.captureHeight = p.getInt("captureHeight", s.captureHeight);
        s.mount = p.getInt("mount", s.mount);
        s.startCamera = p.getInt("startCamera", s.startCamera);
        s.maxDuty = p.getFloat("maxDuty", (float) s.maxDuty);
        s.allowRemoteShutdown = p.getBoolean("allowRemoteShutdown", s.allowRemoteShutdown);
        s.fcLink = p.getString("fcLink", s.fcLink);
        s.fcBaud = p.getInt("fcBaud", s.fcBaud);
        s.fcUdpPort = p.getInt("fcUdpPort", s.fcUdpPort);
        s.fcHost = p.getString("fcHost", s.fcHost);
        s.fcTcpPort = p.getInt("fcTcpPort", s.fcTcpPort);
        s.failsafeAction = p.getString("failsafeAction", s.failsafeAction);
        s.failsafeSeconds = p.getInt("failsafeSeconds", s.failsafeSeconds);
        return s;
    }

    public void save(Context c) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("nodeId", nodeId)
                .putString("token", token)
                .putInt("port", port)
                .putFloat("fps", (float) fps)
                .putInt("streamWidth", streamWidth)
                .putInt("jpegQuality", jpegQuality)
                .putFloat("conf", conf)
                .putFloat("iou", iou)
                .putInt("maxDet", maxDet)
                .putInt("threads", threads)
                .putBoolean("fp16", fp16)
                .putBoolean("detection", detection)
                .putInt("captureWidth", captureWidth)
                .putInt("captureHeight", captureHeight)
                .putInt("mount", mount)
                .putInt("startCamera", startCamera)
                .putFloat("maxDuty", (float) maxDuty)
                .putBoolean("allowRemoteShutdown", allowRemoteShutdown)
                .putString("fcLink", fcLink)
                .putInt("fcBaud", fcBaud)
                .putInt("fcUdpPort", fcUdpPort)
                .putString("fcHost", fcHost)
                .putInt("fcTcpPort", fcTcpPort)
                .putString("failsafeAction", failsafeAction)
                .putInt("failsafeSeconds", failsafeSeconds)
                .apply();
    }
}
