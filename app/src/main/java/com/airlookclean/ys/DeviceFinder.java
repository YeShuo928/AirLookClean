package com.airlookclean.ys;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.wifi.WifiManager;
import android.os.Build;

import java.util.Locale;

/**
 * 完全照抄原版的发现逻辑（com.wifiview.activity.HomePagerActivity）：
 *
 * 1. 前置条件：蓝牙开、WiFi 开、定位服务开（原版 isOPen() 只认 GPS provider，不开就弹“请打开GPS”）
 * 2. startScan(callback) 不带任何 filter/settings，扫到所有 BLE 广播
 * 3. 只认名字里含 "JesHome" 的设备
 * 4. 把广播原始 hex 按 "ff" 切开，取第二段 substring(8,20)，每两位插冒号 → BSSID
 * 5. 拿 SSID + BSSID 直接连热点
 *
 * 这里额外把所有扫到的设备都吐出来，方便看“到底扫没扫到东西”。
 */
public class DeviceFinder {

    public interface Callback {
        void onBle(String name, String mac, String bssid, int rssi, boolean target, String rawHex);
        void onLog(String line);
        void onDone();
    }

    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private BluetoothLeScanner scanner;
    private ScanCallback scanCallback;
    private int count;

    // ---- 前置条件，原版是一个个判断的 ----

    public boolean bluetoothReady(Context ctx, Callback cb) {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null) { cb.onLog("这台机器没有蓝牙"); return false; }
        if (!adapter.isEnabled()) { cb.onLog("蓝牙没开"); return false; }
        return true;
    }

    public boolean wifiReady(Context ctx, Callback cb) {
        WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null || !wm.isWifiEnabled()) { cb.onLog("WiFi 没开"); return false; }
        return true;
    }

    /** 原版 isOPen()：只看 GPS provider，网络定位不算。 */
    public boolean locationReady(Context ctx, Callback cb) {
        LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        boolean on = lm != null && lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
        if (!on) cb.onLog("定位服务（GPS）没开 —— 原版这里会直接拦下来，BLE 扫描在多数机型上也扫不到东西");
        return on;
    }

    public boolean hasScanPermission(Context ctx, Callback cb) {
        String p = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? Manifest.permission.BLUETOOTH_SCAN
                : Manifest.permission.ACCESS_FINE_LOCATION;
        boolean ok = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
        if (!ok) cb.onLog("缺少权限: " + p);
        return ok;
    }

    // ---- 扫描 ----

    public void start(Context ctx, long durationMs, Callback cb) {
        stop();
        count = 0;
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null) { cb.onDone(); return; }
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) { cb.onLog("拿不到 BleScanner"); cb.onDone(); return; }

        scanCallback = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult result) {
                count++;
                BluetoothDevice dev = result.getDevice();
                String name = null;
                try { name = dev.getName(); } catch (SecurityException ignored) {}
                if (name == null && result.getScanRecord() != null) name = result.getScanRecord().getDeviceName();
                if (name == null) name = "";

                byte[] raw = result.getScanRecord() == null ? null : result.getScanRecord().getBytes();
                String hex = hex(raw);
                String bssid = parseBssidByOriginal(hex, raw);
                boolean target = name.toLowerCase(Locale.US).contains("jeshome");

                String mac = "";
                try { mac = dev.getAddress(); } catch (SecurityException ignored) {}
                if (mac == null) mac = "";
                final String fName = name, fMac = mac, fBssid = bssid, fHex = hex;
                final int rssi = result.getRssi();
                final boolean fTarget = target;
                main.post(() -> cb.onBle(fName, fMac, fBssid, rssi, fTarget, fHex));
            }

            @Override public void onScanFailed(int errorCode) {
                main.post(() -> cb.onLog("扫描失败 errorCode=" + errorCode));
            }
        };

        try {
            scanner.startScan(scanCallback);   // 原版就是无参 startScan(callback)
            cb.onLog("开始扫描（无过滤，20 秒）…");
        } catch (SecurityException e) {
            cb.onLog("扫描被拒：" + e.getMessage());
            cb.onDone();
            return;
        }

        main.postDelayed(() -> {
            stop();
            cb.onLog("扫描结束，共收到 " + count + " 个 BLE 广播");
            cb.onDone();
        }, durationMs);
    }

    public void stop() {
        if (scanner != null && scanCallback != null) {
            try { scanner.stopScan(scanCallback); } catch (Exception ignored) {}
        }
        scanner = null;
        scanCallback = null;
    }

    // ---- BSSID 解析 ----

    /**
     * 原版写法：hex.split("ff")[1].substring(8, 20)
     * 同时按 AD 结构做一次校验（company id 66 99 + 标记 20 1a + 6 字节 BSSID）。
     */
    public static String parseBssidByOriginal(String hex, byte[] raw) {
        if (raw != null) {
            String byAd = parseByAd(raw);
            if (byAd != null) return byAd;
        }
        if (hex == null) return null;
        try {
            String[] parts = hex.split("ff");
            if (parts.length > 1 && parts[1].length() >= 20) {
                String s = parts[1].substring(8, 20);
                if (s.matches("[0-9a-f]{12}")) return insertColons(s);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String parseByAd(byte[] d) {
        int i = 0;
        while (i + 1 < d.length) {
            int len = d[i] & 0xff;
            if (len == 0) break;
            if (i + 1 + len > d.length) break;
            int type = d[i + 1] & 0xff;
            // 09 ff 66 99 20 1a + 6 字节 BSSID
            if (type == 0xFF && len >= 10) {
                int c0 = d[i + 2] & 0xff, c1 = d[i + 3] & 0xff;
                int m0 = d[i + 4] & 0xff, m1 = d[i + 5] & 0xff;
                if (c0 == 0x66 && c1 == 0x99 && m0 == 0x20 && m1 == 0x1a) {
                    return mac(d, i + 6);
                }
            }
            i += len + 1;
        }
        return null;
    }

    private static String mac(byte[] d, int off) {
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0; i < 6; i++) {
            if (i > 0) sb.append(':');
            sb.append(String.format(Locale.US, "%02x", d[off + i] & 0xff));
        }
        return sb.toString();
    }

    private static String insertColons(String s) {
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0; i < 12; i += 2) {
            if (i > 0) sb.append(':');
            sb.append(s, i, i + 2);
        }
        return sb.toString();
    }

    public static String hex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xff));
        return sb.toString();
    }
}