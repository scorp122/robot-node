package com.robotnode.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import com.robotnode.core.Logs;

/**
 * Foreground service (type "camera") that runs the node, so it keeps going with the screen off.
 * Holds a partial wake lock (CPU) and a low-latency Wi-Fi lock.
 */
public final class NodeService extends Service {
    public static final String ACTION_START = "com.robotnode.app.action.START";
    public static final String ACTION_STOP = "com.robotnode.app.action.STOP";
    private static final String TAG = "service";
    private static final String CHANNEL = "node";
    private static final int NOTIF_ID = 42;

    public final class LocalBinder extends Binder {
        public NodeService service() {
            return NodeService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private NodeEngine engine;
    private boolean starting;
    private boolean stopRequested;
    private volatile String lastError;
    private volatile String notifText = "Running";
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    @Override
    public void onCreate() {
        super.onCreate();
        AppLog.install();
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Robot Node", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Shown while the robot node is running");
        ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).createNotificationChannel(ch);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            stopNode();
        } else if (ACTION_START.equals(action)) {
            startNode();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopNode();
        super.onDestroy();
    }

    NodeEngine engine() {
        synchronized (lock) {
            return engine;
        }
    }

    boolean isActive() {
        synchronized (lock) {
            return engine != null || starting;
        }
    }

    String lastError() {
        return lastError;
    }

    private void goForeground(String text) {
        Notification n = notification(text);
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    void startNode() {
        // every startForegroundService() must be answered with startForeground(), even when already running
        try {
            goForeground(isActive() ? notifText : "Starting...");
        } catch (RuntimeException e) {
            if (!isActive()) {
                lastError = "Could not start the foreground service: " + e.getMessage();
                Logs.e(TAG, lastError, e);
                stopSelf();
            }
            return;
        }
        synchronized (lock) {
            if (engine != null || starting) {
                return;
            }
            starting = true;
            stopRequested = false;
        }
        lastError = null;
        acquireLocks();
        final Settings cfg = Settings.load(this);
        new Thread(new Runnable() {
            @Override
            public void run() {
                NodeEngine e = new NodeEngine(NodeService.this, cfg, new Runnable() {
                    @Override
                    public void run() {
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                stopNode();
                            }
                        });
                    }
                });
                boolean ok = false;
                try {
                    e.start();
                    ok = true;
                } catch (Throwable t) {
                    lastError = "Start failed: " + t;
                    Logs.e(TAG, lastError, t);
                }
                boolean discard;
                synchronized (lock) {
                    starting = false;
                    discard = !ok || stopRequested;
                    if (!discard) {
                        engine = e;
                    }
                }
                if (discard) {
                    try {
                        e.stop();
                    } catch (Throwable ignored) {
                        // best effort
                    }
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            finishStop();
                        }
                    });
                } else {
                    final String text = "Ground station: http://" + NodeEngine.localIp() + ":" + cfg.port;
                    notifText = text;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).notify(NOTIF_ID, notification(text));
                        }
                    });
                }
            }
        }, "node-start").start();
    }

    void stopNode() {
        final NodeEngine e;
        synchronized (lock) {
            stopRequested = true;
            e = engine;
            engine = null;
            if (e == null && starting) {
                return;   // the start thread sees stopRequested and cleans up
            }
        }
        if (e != null) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        e.stop();
                    } catch (Throwable t) {
                        Logs.e(TAG, "stop failed", t);
                    }
                }
            }, "node-stop").start();
        }
        finishStop();
    }

    private void finishStop() {
        releaseLocks();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void acquireLocks() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "robotnode:node");
            wakeLock.setReferenceCounted(false);
        }
        wakeLock.acquire();
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null && wifiLock == null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "robotnode:wifi");
            wifiLock.setReferenceCounted(false);
        }
        if (wifiLock != null) {
            wifiLock.acquire();
        }
    }

    private void releaseLocks() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
        }
    }

    private Notification notification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, NodeService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_node)
                .setContentTitle("Robot Node is running")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat_node), "Stop", stop).build());
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b.build();
    }
}
