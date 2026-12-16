package com.thadinana.gsc;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;

import androidx.core.content.ContextCompat;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import com.hoho.android.usbserial.util.SerialInputOutputManager;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** Minimal USB serial plugin (CDC-ACM, CP210x, CH34x, FTDI ...) built on usb-serial-for-android. */
@CapacitorPlugin(name = "UsbSerial")
public class UsbSerialPlugin extends Plugin implements SerialInputOutputManager.Listener {

    private static final String ACTION_USB_PERMISSION = "com.thadinana.gsc.USB_PERMISSION";

    private UsbManager usb;
    private UsbSerialPort port;
    private SerialInputOutputManager io;
    private PluginCall pendingCall;
    private UsbSerialDriver pendingDriver;
    private int pendingBaud = 115200;
    private BroadcastReceiver receiver;

    @PluginMethod
    public void connect(PluginCall call) {
        usb = (UsbManager) getContext().getSystemService(Context.USB_SERVICE);
        pendingBaud = call.getInt("baudRate", 115200);
        List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usb);
        if (drivers.isEmpty()) {
            call.reject("No USB serial device found. Check the cable / OTG.");
            return;
        }
        UsbSerialDriver driver = drivers.get(0);
        if (usb.hasPermission(driver.getDevice())) {
            open(driver, call);
            return;
        }
        pendingCall = call;
        pendingDriver = driver;
        registerReceiverOnce();
        Intent intent = new Intent(ACTION_USB_PERMISSION).setPackage(getContext().getPackageName());
        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0;
        PendingIntent pi = PendingIntent.getBroadcast(getContext(), 0, intent, flags);
        usb.requestPermission(driver.getDevice(), pi);
    }

    private void registerReceiverOnce() {
        if (receiver != null) return;
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!ACTION_USB_PERMISSION.equals(intent.getAction())) return;
                PluginCall c = pendingCall;
                UsbSerialDriver d = pendingDriver;
                pendingCall = null;
                pendingDriver = null;
                if (c == null || d == null) return;
                if (usb.hasPermission(d.getDevice())) open(d, c);
                else c.reject("USB permission denied");
            }
        };
        ContextCompat.registerReceiver(getContext(), receiver, new IntentFilter(ACTION_USB_PERMISSION),
                ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    private void open(UsbSerialDriver driver, PluginCall call) {
        try {
            closePort();
            UsbDeviceConnection conn = usb.openDevice(driver.getDevice());
            if (conn == null) {
                call.reject("Cannot open USB device");
                return;
            }
            port = driver.getPorts().get(0);
            port.open(conn);
            port.setParameters(pendingBaud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
            try { port.setDTR(true); } catch (Exception ignored) { }
            io = new SerialInputOutputManager(port, this);
            io.start();
            call.resolve();
        } catch (Exception e) {
            call.reject("USB open failed: " + e.getMessage());
        }
    }

    @PluginMethod
    public void write(PluginCall call) {
        try {
            String data = call.getString("data", "");
            if (port == null) { call.reject("Not connected"); return; }
            port.write(data.getBytes(StandardCharsets.UTF_8), 1000);
            call.resolve();
        } catch (Exception e) {
            call.reject("Write failed: " + e.getMessage());
        }
    }

    @PluginMethod
    public void disconnect(PluginCall call) {
        closePort();
        call.resolve();
    }

    private void closePort() {
        try { if (io != null) { io.setListener(null); io.stop(); } } catch (Exception ignored) { }
        io = null;
        try { if (port != null) port.close(); } catch (Exception ignored) { }
        port = null;
    }

    @Override
    public void onNewData(byte[] data) {
        JSObject ret = new JSObject();
        ret.put("data", new String(data, StandardCharsets.UTF_8));
        notifyListeners("data", ret);
    }

    @Override
    public void onRunError(Exception e) {
        JSObject ret = new JSObject();
        ret.put("message", e.getMessage());
        notifyListeners("error", ret);
    }

    @Override
    protected void handleOnDestroy() {
        closePort();
        if (receiver != null) {
            try { getContext().unregisterReceiver(receiver); } catch (Exception ignored) { }
            receiver = null;
        }
    }
}
