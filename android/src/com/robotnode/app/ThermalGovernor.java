package com.robotnode.app;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;

/**
 * Scales the frame rate down as the phone heats up, from Android's thermal status, the thermal
 * headroom forecast (Android 11+) and the battery temperature. At critical temperature detection
 * pauses until things cool down.
 */
final class ThermalGovernor {
    private final Context ctx;
    private final PowerManager pm;
    private volatile double scale = 1.0;
    private volatile boolean critical;
    private volatile int status;
    private volatile float headroom = Float.NaN;
    private volatile double batteryTemp = Double.NaN;
    private volatile int batteryPct = -1;
    private volatile boolean charging;

    ThermalGovernor(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
    }

    void poll() {
        int st = pm.getCurrentThermalStatus();
        status = st;
        float hr = Float.NaN;
        if (Build.VERSION.SDK_INT >= 30) {
            hr = pm.getThermalHeadroom(10);
        }
        headroom = hr;
        Intent b = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        double temp = Double.NaN;
        if (b != null) {
            int t = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            temp = t == Integer.MIN_VALUE ? Double.NaN : t / 10.0;
            int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int max = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            batteryPct = level >= 0 && max > 0 ? Math.round(100f * level / max) : -1;
            charging = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        }
        batteryTemp = temp;

        double s = 1.0;
        if (st >= PowerManager.THERMAL_STATUS_CRITICAL) {
            s = 0.4;
        } else if (st >= PowerManager.THERMAL_STATUS_SEVERE) {
            s = 0.5;
        } else if (st >= PowerManager.THERMAL_STATUS_MODERATE) {
            s = 0.75;
        }
        if (!Float.isNaN(hr)) {   // headroom 1.0 = throttling imminent
            if (hr >= 1.0f) {
                s = Math.min(s, 0.4);
            } else if (hr > 0.75f) {
                s = Math.min(s, 1.0 - 2.0 * (hr - 0.75f));
            }
        }
        if (!Double.isNaN(temp) && temp > 40) {
            s = Math.min(s, Math.max(0.4, 1.0 - (temp - 40) * 0.1));
        }
        scale = s;
        boolean crit = critical;
        if (st >= PowerManager.THERMAL_STATUS_CRITICAL || (!Double.isNaN(temp) && temp >= 50)) {
            crit = true;
        } else if (crit && st < PowerManager.THERMAL_STATUS_SEVERE && (Double.isNaN(temp) || temp < 46)) {
            crit = false;   // hysteresis: stay paused until clearly cooler
        }
        critical = crit;
    }

    double scale() {
        return scale;
    }

    boolean critical() {
        return critical;
    }

    double batteryTemp() {
        return batteryTemp;
    }

    int batteryPct() {
        return batteryPct;
    }

    boolean charging() {
        return charging;
    }

    float headroom() {
        return headroom;
    }

    String statusName() {
        return nameOf(status);
    }

    static String nameOf(int s) {
        switch (s) {
            case PowerManager.THERMAL_STATUS_NONE:
                return "none";
            case PowerManager.THERMAL_STATUS_LIGHT:
                return "light";
            case PowerManager.THERMAL_STATUS_MODERATE:
                return "moderate";
            case PowerManager.THERMAL_STATUS_SEVERE:
                return "severe";
            case PowerManager.THERMAL_STATUS_CRITICAL:
                return "critical";
            case PowerManager.THERMAL_STATUS_EMERGENCY:
                return "emergency";
            case PowerManager.THERMAL_STATUS_SHUTDOWN:
                return "shutdown";
            default:
                return "unknown";
        }
    }
}
