package com.robotnode.app;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;

import com.hoho.android.usbserial.driver.CdcAcmSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import com.robotnode.core.link.ByteLink;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * MAVLink over a USB cable (phone USB-C OTG): flight controllers' own USB port (CDC-ACM, e.g.
 * Pixhawk/Cube/Matek), or a USB-serial adapter on a TELEM port (FTDI, CP210x, CH34x, PL2303).
 */
final class UsbSerialLink {
    static final String ACTION_PERMISSION = "com.robotnode.app.USB_PERMISSION";
    private static volatile long lastRequest;

    private UsbSerialLink() {
    }

    static String describe(UsbDevice d) {
        String name = d.getProductName();
        if (name == null || name.trim().isEmpty()) {
            name = d.getManufacturerName();
        }
        return (name == null ? "device" : name.trim()) + String.format(Locale.ROOT, " %04x:%04x", d.getVendorId(), d.getProductId());
    }

    /** First attached USB serial device, or null. */
    static UsbSerialDriver find(Context ctx) {
        UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        if (um == null) {
            return null;
        }
        List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(um);
        UsbSerialDriver pick = null;
        for (UsbSerialDriver d : drivers) {
            if (pick == null || (d instanceof CdcAcmSerialDriver && !(pick instanceof CdcAcmSerialDriver))) {
                pick = d;   // a flight controller's own USB port beats an adapter
            }
        }
        return pick;
    }

    /** Asks Android for permission to use the device (at most every 15 s; the dialog stays up until answered). */
    static void requestPermission(Context ctx, UsbDevice dev) {
        long now = System.currentTimeMillis();
        if (now - lastRequest < 15000) {
            return;
        }
        lastRequest = now;
        UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        Intent i = new Intent(ACTION_PERMISSION).setPackage(ctx.getPackageName());
        int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
        um.requestPermission(dev, PendingIntent.getBroadcast(ctx, 0, i, flags));
    }

    static ByteLink.Factory factory(final Context appCtx, final int baud) {
        return new ByteLink.Factory() {
            @Override
            public ByteLink open() throws IOException {
                UsbSerialDriver driver = find(appCtx);
                if (driver == null) {
                    throw new IOException("No USB flight controller found. Connect it with a USB OTG cable.");
                }
                final UsbDevice dev = driver.getDevice();
                UsbManager um = (UsbManager) appCtx.getSystemService(Context.USB_SERVICE);
                if (!um.hasPermission(dev)) {
                    requestPermission(appCtx, dev);
                    throw new IOException("Waiting for USB permission: tap OK on the phone");
                }
                UsbDeviceConnection conn = um.openDevice(dev);
                if (conn == null) {
                    throw new IOException("Could not open " + UsbSerialLink.describe(dev));
                }
                final UsbSerialPort port = driver.getPorts().get(0);
                try {
                    port.open(conn);
                } catch (IOException e) {
                    conn.close();
                    throw e;
                }
                try {
                    port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
                } catch (IOException | UnsupportedOperationException e) {
                    if (!(driver instanceof CdcAcmSerialDriver)) {   // CDC ports ignore the baud rate anyway
                        port.close();
                        throw new IOException("Could not set " + baud + " baud: " + e.getMessage());
                    }
                }
                try {
                    port.setDTR(true);
                    port.setRTS(true);
                } catch (IOException | UnsupportedOperationException ignored) {
                    // not all adapters have control lines
                }
                final String desc = "USB " + UsbSerialLink.describe(dev) + (driver instanceof CdcAcmSerialDriver ? "" : " @" + baud);
                return new ByteLink() {
                    @Override
                    public int read(byte[] buf) throws IOException {
                        return port.read(buf, 250);
                    }

                    @Override
                    public void write(byte[] data) throws IOException {
                        port.write(data, 1000);
                    }

                    @Override
                    public String describe() {
                        return desc;
                    }

                    @Override
                    public void close() throws IOException {
                        port.close();
                    }
                };
            }

            @Override
            public String describe() {
                return "USB (" + baud + " baud for adapters)";
            }
        };
    }
}
