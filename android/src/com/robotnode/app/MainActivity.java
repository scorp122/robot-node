package com.robotnode.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.hoho.android.usbserial.driver.UsbSerialDriver;

import java.util.ArrayList;
import java.util.Locale;

/** The phone's own screen: start/stop, the ground-station address, status, camera preview and settings. */
public final class MainActivity extends Activity {
    private static final int ACCENT = 0xFFA01F88;
    private static final int OK = 0xFF11743F;
    private static final int WARN = 0xFFBF2A1C;
    private static final int REQ_PERMS = 7;
    private static final String[] LINKS = {"none", "usb", "udp", "tcp"};
    private static final String[] LINK_NAMES = {"None (camera only)", "USB cable (OTG)", "Wi-Fi telemetry (UDP)", "TCP (e.g. simulator on a PC)"};
    private static final String[] BAUDS = {"57600", "115200", "230400", "460800", "921600"};
    private static final String[] FAILSAFES = {"AUTO", "RTL", "LAND", "HOLD", "NONE"};
    private static final String[] FAILSAFE_NAMES = {"Best for the vehicle", "Return home", "Land", "Hold position", "Nothing"};
    private static final String[] LENSES = {"Main", "Front", "Ultrawide", "Telephoto"};

    private final Handler ui = new Handler(Looper.getMainLooper());
    private NodeService service;
    private Settings cfg;
    private boolean dark;
    private Button startBtn;
    private TextView address;
    private TextView addressHint;
    private TextView status;
    private TextView usbLine;
    private TextView logView;
    private ImageView preview;
    private RadioGroup mountGroup;
    // settings form
    private EditText name;
    private EditText token;
    private EditText port;
    private Spinner link;
    private Spinner baud;
    private EditText udpPort;
    private EditText tcpHost;
    private EditText tcpPort;
    private Spinner failsafe;
    private EditText failsafeSec;
    private Spinner startLens;
    private EditText fps;
    private EditText width;
    private EditText quality;
    private Switch detection;
    private EditText conf;
    private EditText threads;
    private Switch fp16;
    private Switch shutdown;
    private LinearLayout usbBox;
    private LinearLayout udpBox;
    private LinearLayout tcpBox;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName n, IBinder b) {
            service = ((NodeService.LocalBinder) b).service();
            refresh();
        }

        @Override
        public void onServiceDisconnected(ComponentName n) {
            service = null;
        }
    };

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            ui.postDelayed(this, 1000);
        }
    };

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private int ink() {
        return dark ? 0xFFD6E0E6 : 0xFF17212B;
    }

    private int ink2() {
        return dark ? 0xFF8A9AA5 : 0xFF4F5E69;
    }

    private TextView text(String s, float sp, boolean bold, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return t;
    }

    private TextView heading(String s) {
        TextView t = text(s, 16, true, ink());
        t.setPadding(0, dp(22), 0, dp(6));
        return t;
    }

    private GradientDrawable box(int stroke, int fill) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(10));
        g.setStroke(dp(1.5f), stroke);
        g.setColor(fill);
        return g;
    }

    private EditText field(LinearLayout parent, String label, String value, int inputType) {
        parent.addView(text(label, 13, false, ink2()));
        EditText e = new EditText(this);
        e.setText(value);
        e.setInputType(inputType);
        e.setSingleLine(true);
        e.setTextColor(ink());
        parent.addView(e, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return e;
    }

    private Spinner spinner(LinearLayout parent, String label, String[] items, int selected) {
        parent.addView(text(label, 13, false, ink2()));
        Spinner s = new Spinner(this);
        ArrayAdapter<String> a = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, items);
        s.setAdapter(a);
        s.setSelection(Math.max(0, selected));
        parent.addView(s, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        return s;
    }

    private Switch toggle(LinearLayout parent, String label, boolean on) {
        Switch s = new Switch(this);
        s.setText(label);
        s.setTextColor(ink());
        s.setChecked(on);
        s.setPadding(0, dp(8), 0, dp(8));
        parent.addView(s, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return s;
    }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private static int indexOf(String[] arr, String v) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i].equalsIgnoreCase(v)) {
                return i;
            }
        }
        return 0;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        AppLog.install();
        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        cfg = Settings.load(this);
        final int bg = dark ? 0xFF0C131A : 0xFFE9EEEC;
        final int panel = dark ? 0xFF111B24 : 0xFFF7F9F8;

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(bg);
        LinearLayout root = column();
        root.setPadding(dp(16), dp(16), dp(16), dp(32));
        scroll.addView(root);

        TextView title = text("Robot Node", 24, true, ink());
        root.addView(title);
        root.addView(text("Camera, object detection and flight controller link, with a ground station page for any browser. Version "
                + NodeEngine.VERSION, 13, false, ink2()));

        startBtn = new Button(this);
        startBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        startBtn.setAllCaps(false);
        startBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (service != null && service.isActive()) {
                    startService(new Intent(MainActivity.this, NodeService.class).setAction(NodeService.ACTION_STOP));
                } else {
                    startWithPermissions();
                }
            }
        });
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60));
        sp.topMargin = dp(14);
        root.addView(startBtn, sp);

        // ground station address
        LinearLayout gs = column();
        gs.setPadding(dp(14), dp(12), dp(14), dp(12));
        gs.setBackground(box(ACCENT, panel));
        gs.addView(text("Ground station", 13, false, ink2()));
        address = text("Start the node", 22, true, ACCENT);
        address.setTextIsSelectable(true);
        gs.addView(address);
        addressHint = text("Open this address in a browser on a computer, tablet or another phone on the same Wi-Fi, "
                + "or connected to this phone's hotspot.", 13, false, ink2());
        gs.addView(addressHint);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button copy = new Button(this);
        copy.setAllCaps(false);
        copy.setText("Copy address");
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("Robot Node", currentUrl()));
                Toast.makeText(MainActivity.this, "Copied " + currentUrl(), Toast.LENGTH_SHORT).show();
            }
        });
        Button open = new Button(this);
        open.setAllCaps(false);
        open.setText("Open on this phone");
        open.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:" + cfg.port + "/")));
                } catch (RuntimeException e) {
                    Toast.makeText(MainActivity.this, "No browser found", Toast.LENGTH_SHORT).show();
                }
            }
        });
        row.addView(copy);
        row.addView(open);
        gs.addView(row);
        LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gp.topMargin = dp(14);
        root.addView(gs, gp);

        status = text("", 14, false, ink());
        status.setPadding(0, dp(12), 0, 0);
        status.setLineSpacing(0, 1.15f);
        root.addView(status);
        usbLine = text("", 13, false, ink2());
        root.addView(usbLine);

        // preview + mount
        root.addView(heading("Camera"));
        preview = new ImageView(this);
        preview.setBackgroundColor(Color.BLACK);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setAdjustViewBounds(true);
        root.addView(preview, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200)));
        root.addView(text("How is the phone mounted? Pick the setting that makes the picture upright.", 13, false, ink2()));
        mountGroup = new RadioGroup(this);
        mountGroup.setOrientation(RadioGroup.HORIZONTAL);
        final int[] mounts = {0, 90, 180, 270};
        for (int i = 0; i < mounts.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setId(1000 + mounts[i]);
            rb.setText(mounts[i] + "°");
            rb.setTextColor(ink());
            mountGroup.addView(rb);
        }
        mountGroup.check(1000 + cfg.mount);
        mountGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup g, int id) {
                cfg.mount = id - 1000;
                Settings s = Settings.load(MainActivity.this);
                s.mount = cfg.mount;
                s.save(MainActivity.this);
                NodeEngine e = service == null ? null : service.engine();
                if (e != null) {
                    e.cfg.mount = cfg.mount;   // applies to the next frame
                }
            }
        });
        root.addView(mountGroup);

        // settings
        root.addView(heading("Robot"));
        name = field(root, "Name shown on the ground station", cfg.nodeId, InputType.TYPE_CLASS_TEXT);
        token = field(root, "Access token (optional; the browser asks for it once)", cfg.token,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);

        root.addView(heading("Flight controller"));
        link = spinner(root, "Connection", LINK_NAMES, indexOf(LINKS, cfg.fcLink));
        usbBox = column();
        baud = spinner(usbBox, "Baud rate (only for USB-serial adapters on a TELEM port; the controller's own USB port ignores it)",
                BAUDS, indexOf(BAUDS, String.valueOf(cfg.fcBaud)));
        root.addView(usbBox);
        udpBox = column();
        udpPort = field(udpBox, "Listen on UDP port (the bridge sends here)", String.valueOf(cfg.fcUdpPort), InputType.TYPE_CLASS_NUMBER);
        root.addView(udpBox);
        tcpBox = column();
        tcpHost = field(tcpBox, "Host (e.g. the PC running ArduPilot SITL)", cfg.fcHost, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        tcpPort = field(tcpBox, "TCP port", String.valueOf(cfg.fcTcpPort), InputType.TYPE_CLASS_NUMBER);
        root.addView(tcpBox);
        link.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                showLinkFields(pos);
            }

            @Override
            public void onNothingSelected(AdapterView<?> p) {
            }
        });
        showLinkFields(indexOf(LINKS, cfg.fcLink));
        failsafe = spinner(root, "If the ground station page goes quiet while you have control and the vehicle is armed",
                FAILSAFE_NAMES, indexOf(FAILSAFES, cfg.failsafeAction));
        failsafeSec = field(root, "... after this many seconds (2-60)", String.valueOf(cfg.failsafeSeconds), InputType.TYPE_CLASS_NUMBER);

        root.addView(heading("Video and detection"));
        startLens = spinner(root, "Lens at start", LENSES, cfg.startCamera);
        fps = field(root, "Target frames per second", String.format(Locale.ROOT, "%.0f", cfg.fps), InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        width = field(root, "Video width sent to browsers (pixels)", String.valueOf(cfg.streamWidth), InputType.TYPE_CLASS_NUMBER);
        quality = field(root, "JPEG quality (10-100)", String.valueOf(cfg.jpegQuality), InputType.TYPE_CLASS_NUMBER);
        detection = toggle(root, "Detect objects (YOLOv8n)", cfg.detection);
        conf = field(root, "Minimum confidence (0.05-0.95)", String.format(Locale.ROOT, "%.2f", cfg.conf), InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        threads = field(root, "Detection threads (1-8)", String.valueOf(cfg.threads), InputType.TYPE_CLASS_NUMBER);
        fp16 = toggle(root, "Half-precision maths (FP16; faster on some phones)", cfg.fp16);

        root.addView(heading("Network"));
        port = field(root, "Web port", String.valueOf(cfg.port), InputType.TYPE_CLASS_NUMBER);
        shutdown = toggle(root, "Allow the SHUTDOWN command from the network", cfg.allowRemoteShutdown);

        Button save = new Button(this);
        save.setAllCaps(false);
        save.setText("Save settings");
        save.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveForm();
            }
        });
        LinearLayout.LayoutParams svp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        svp.topMargin = dp(12);
        root.addView(save, svp);

        root.addView(heading("Good to know"));
        StringBuilder help = new StringBuilder();
        String brand = (Build.MANUFACTURER + " " + Build.BRAND).toLowerCase(Locale.ROOT);
        if (brand.contains("huawei") || brand.contains("honor")) {
            help.append("This phone's battery manager stops background apps. Open Settings > Battery > App launch > Robot Node, "
                    + "turn off \"Manage automatically\" and allow all three options. If the flight controller is not found, "
                    + "look for an OTG switch in Settings.\n\n");
        }
        help.append("Keep an RC transmitter as a backup when flying. The flight controller does the flying; this phone sends "
                + "commands and watches the ground station. In ArduPilot, set FS_GCS_ENABLE so the vehicle also returns "
                + "home if this phone stops.");
        root.addView(text(help.toString(), 13, false, ink2()));

        root.addView(heading("Log"));
        logView = text("", 11, false, ink2());
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        root.addView(logView);

        setContentView(scroll);
        handleUsbIntent(getIntent());
    }

    private void showLinkFields(int pos) {
        usbBox.setVisibility(pos == 1 ? View.VISIBLE : View.GONE);
        udpBox.setVisibility(pos == 2 ? View.VISIBLE : View.GONE);
        tcpBox.setVisibility(pos == 3 ? View.VISIBLE : View.GONE);
    }

    private static int intIn(EditText e, int min, int max, int fallback) {
        try {
            int v = Integer.parseInt(e.getText().toString().trim());
            return v >= min && v <= max ? v : fallback;
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static double numIn(EditText e, double min, double max, double fallback) {
        try {
            double v = Double.parseDouble(e.getText().toString().trim());
            return v >= min && v <= max ? v : fallback;
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private void saveForm() {
        Settings s = Settings.load(this);
        String n = name.getText().toString().trim();
        s.nodeId = n.isEmpty() ? Settings.defaultName() : n;
        s.token = token.getText().toString().trim();
        s.port = intIn(port, 1024, 65535, s.port);
        s.fcLink = LINKS[link.getSelectedItemPosition()];
        s.fcBaud = Integer.parseInt(BAUDS[baud.getSelectedItemPosition()]);
        s.fcUdpPort = intIn(udpPort, 1, 65535, s.fcUdpPort);
        s.fcHost = tcpHost.getText().toString().trim();
        s.fcTcpPort = intIn(tcpPort, 1, 65535, s.fcTcpPort);
        if ("tcp".equals(s.fcLink) && s.fcHost.isEmpty()) {
            Toast.makeText(this, "Enter the TCP host", Toast.LENGTH_LONG).show();
            return;
        }
        s.failsafeAction = FAILSAFES[failsafe.getSelectedItemPosition()];
        s.failsafeSeconds = intIn(failsafeSec, 2, 60, s.failsafeSeconds);
        s.startCamera = startLens.getSelectedItemPosition();
        s.fps = numIn(fps, 1, 60, s.fps);
        s.streamWidth = intIn(width, 160, 1920, s.streamWidth);
        s.jpegQuality = intIn(quality, 10, 100, s.jpegQuality);
        s.detection = detection.isChecked();
        s.conf = (float) numIn(conf, 0.05, 0.95, s.conf);
        s.threads = intIn(threads, 1, 8, s.threads);
        s.fp16 = fp16.isChecked();
        s.allowRemoteShutdown = shutdown.isChecked();
        s.mount = cfg.mount;
        s.save(this);
        cfg = s;
        boolean running = service != null && service.isActive();
        Toast.makeText(this, running ? "Saved. Stop and start the node to apply." : "Saved", Toast.LENGTH_LONG).show();
    }

    private String currentUrl() {
        NodeEngine e = service == null ? null : service.engine();
        int p = e != null ? e.cfg.port : cfg.port;
        return "http://" + NodeEngine.localIp() + ":" + p + "/";
    }

    private void startWithPermissions() {
        ArrayList<String> need = new ArrayList<String>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.CAMERA);
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            need.add("android.permission.POST_NOTIFICATIONS");
        }
        if (need.isEmpty()) {
            startNodeService();
        } else {
            requestPermissions(need.toArray(new String[0]), REQ_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (code != REQ_PERMS) {
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startNodeService();
        } else {
            Toast.makeText(this, "The camera permission is needed to run the node", Toast.LENGTH_LONG).show();
        }
    }

    private void startNodeService() {
        Intent i = new Intent(this, NodeService.class).setAction(NodeService.ACTION_START);
        startForegroundService(i);
        bindService(new Intent(this, NodeService.class), conn, Context.BIND_AUTO_CREATE);
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                refresh();
            }
        }, 300);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleUsbIntent(intent);
    }

    private void handleUsbIntent(Intent intent) {
        if (intent != null && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (d != null) {
                Toast.makeText(this, "USB device connected: " + UsbSerialLink.describe(d), Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        bindService(new Intent(this, NodeService.class), conn, Context.BIND_AUTO_CREATE);
        ui.post(tick);
    }

    @Override
    protected void onStop() {
        ui.removeCallbacks(tick);
        NodeEngine e = service == null ? null : service.engine();
        if (e != null && e.processor != null) {
            e.processor.listener = null;
        }
        try {
            unbindService(conn);
        } catch (IllegalArgumentException ignored) {
            // not bound
        }
        service = null;
        super.onStop();
    }

    private void refresh() {
        boolean active = service != null && service.isActive();
        NodeEngine e = service == null ? null : service.engine();
        startBtn.setText(active ? "Stop the node" : "Start the node");
        startBtn.setBackground(box(active ? WARN : ACCENT, active ? Color.TRANSPARENT : ACCENT));
        startBtn.setTextColor(active ? WARN : Color.WHITE);
        if (e != null) {
            address.setText(currentUrl());
            addressHint.setVisibility(View.VISIBLE);
            if (e.processor != null && e.processor.listener == null) {
                e.processor.listener = new FrameProcessor.PreviewListener() {
                    private long last;

                    @Override
                    public void onPreview(final Bitmap bmp) {
                        long now = System.currentTimeMillis();
                        if (now - last < 150) {
                            return;
                        }
                        last = now;
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                preview.setImageBitmap(bmp);
                            }
                        });
                    }
                };
            }
            StringBuilder sb = new StringBuilder();
            sb.append("Video: ").append(e.videoLine()).append('\n');
            sb.append(e.flightLine()).append('\n');
            sb.append("Phone: ").append(e.thermal.statusName()).append(" thermal state");
            if (!Double.isNaN(e.thermal.batteryTemp())) {
                sb.append(String.format(Locale.ROOT, ", battery %.0f °C", e.thermal.batteryTemp()));
            }
            if (e.thermal.batteryPct() >= 0) {
                sb.append(", ").append(e.thermal.batteryPct()).append('%').append(e.thermal.charging() ? " charging" : "");
            }
            if (e.problem != null) {
                sb.append('\n').append(e.problem);
            }
            status.setText(sb.toString());
            status.setTextColor(ink());
        } else {
            address.setText(active ? "Starting..." : "Start the node");
            addressHint.setVisibility(View.GONE);
            String err = service == null ? null : service.lastError();
            status.setText(err == null ? "" : err);
            status.setTextColor(err == null ? ink() : WARN);
        }
        UsbSerialDriver d = UsbSerialLink.find(this);
        if (d == null) {
            usbLine.setText("USB: no flight controller or serial adapter connected");
        } else {
            UsbManager um = (UsbManager) getSystemService(Context.USB_SERVICE);
            boolean perm = um.hasPermission(d.getDevice());
            usbLine.setText("USB: " + UsbSerialLink.describe(d.getDevice()) + (perm ? " (ready)" : " (waiting for permission)"));
            usbLine.setTextColor(perm ? OK : ink2());
        }
        logView.setText(AppLog.text());
    }
}
