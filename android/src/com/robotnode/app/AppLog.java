package com.robotnode.app;

import android.util.Log;

import com.robotnode.core.Logs;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;

/** Sends core logs to logcat ("RobotNode/...") and keeps the last lines for the phone screen. */
final class AppLog {
    private static final int MAX = 80;
    private static final ArrayDeque<String> LINES = new ArrayDeque<String>();
    private static volatile boolean installed;

    private AppLog() {
    }

    static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        Logs.setSink(new Logs.Sink() {
            @Override
            public void log(char level, String tag, String msg, Throwable t) {
                String full = "RobotNode/" + tag;
                switch (level) {
                    case 'E':
                        Log.e(full, msg, t);
                        break;
                    case 'W':
                        Log.w(full, msg, t);
                        break;
                    case 'I':
                        Log.i(full, msg);
                        break;
                    default:
                        Log.d(full, msg);
                }
                if (level != 'D') {
                    add(new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date()) + " " + level + " " + tag + ": " + msg
                            + (t != null ? " (" + t + ")" : ""));
                }
            }
        });
    }

    private static synchronized void add(String line) {
        LINES.addLast(line);
        while (LINES.size() > MAX) {
            LINES.removeFirst();
        }
    }

    /** Newest first. */
    static synchronized String text() {
        StringBuilder sb = new StringBuilder();
        Iterator<String> it = LINES.descendingIterator();
        while (it.hasNext()) {
            sb.append(it.next()).append('\n');
        }
        return sb.toString();
    }
}
