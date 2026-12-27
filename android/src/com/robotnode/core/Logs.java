package com.robotnode.core;

import java.util.concurrent.ConcurrentHashMap;

/** Tiny logging facade: logcat on Android (see AppLog), stderr elsewhere. */
public final class Logs {
    public interface Sink {
        void log(char level, String tag, String msg, Throwable t);
    }

    private static volatile Sink sink = new Sink() {
        @Override
        public void log(char level, String tag, String msg, Throwable t) {
            System.err.println(level + "/" + tag + ": " + msg);
            if (t != null) {
                t.printStackTrace();
            }
        }
    };
    private static final ConcurrentHashMap<String, Long> LAST = new ConcurrentHashMap<String, Long>();

    private Logs() {
    }

    public static void setSink(Sink s) {
        sink = s;
    }

    public static void d(String tag, String msg) {
        sink.log('D', tag, msg, null);
    }

    public static void i(String tag, String msg) {
        sink.log('I', tag, msg, null);
    }

    public static void w(String tag, String msg) {
        sink.log('W', tag, msg, null);
    }

    public static void w(String tag, String msg, Throwable t) {
        sink.log('W', tag, msg, t);
    }

    public static void e(String tag, String msg, Throwable t) {
        sink.log('E', tag, msg, t);
    }

    /** True at most once per interval for a key: throttles repeated messages. */
    public static boolean ready(String key, long intervalMs) {
        long now = System.currentTimeMillis();
        Long last = LAST.get(key);
        if (last != null && now - last < intervalMs) {
            return false;
        }
        LAST.put(key, now);
        return true;
    }
}
