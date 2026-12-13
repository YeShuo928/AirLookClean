package com.airlookclean.ys;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends Activity {

    private TextView status;
    private TextView logView;
    private EditText ipEdit;
    private EditText portEdit;
    private LinearLayout results;
    private MjpegView preview;
    private TextView previewHint;
    private TextView deviceEmpty;

    private DeviceFinder finder;
    private WifiConnector wifiConnector;
    private WifiManager wifiManager;

    private MjpegStream stream;
    private Mp4Recorder recorder;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService decodeExec = Executors.newSingleThreadExecutor();
    private final ExecutorService ioExec = Executors.newSingleThreadExecutor();
    private final AtomicBoolean decoding = new AtomicBoolean(false);
    private final AtomicInteger frameCount = new AtomicInteger();

    private volatile byte[] lastJpeg;
    private volatile int lastW, lastH;
    private boolean previewing;
    private boolean autoConnecting;
    private boolean nativeFallbackStarted;
    private boolean pendingScan;
    private NativePreview nativePreview;
    private Bitmap lastBitmap;
    private volatile boolean keepAliveRunning;
    private Thread keepAliveThread;
    private volatile String deviceIp = "192.168.0.10";
    private java.io.File libFile;
    private final java.util.Set<String> seenMacs = new java.util.HashSet<>();

    private BroadcastReceiver wifiReceiver;
    private final List<Attempt> attemptList = new ArrayList<>();

    private static final int REQ = 1001;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        status = findViewById(R.id.status);
        logView = findViewById(R.id.log);
        ipEdit = findViewById(R.id.ip);
        portEdit = findViewById(R.id.port);
        results = findViewById(R.id.results);
        preview = findViewById(R.id.preview);
        previewHint = findViewById(R.id.previewHint);
        deviceEmpty = findViewById(R.id.deviceEmpty);

        final TextView logToggle = findViewById(R.id.logToggle);
        logToggle.setOnClickListener(v -> {
            boolean show = logView.getVisibility() != View.VISIBLE;
            logView.setVisibility(show ? View.VISIBLE : View.GONE);
            logToggle.setText(show ? "运行日志  \u2303" : "运行日志  \u2304");
        });

        libFile = LibProvider.targetFile(this);
        com.wifiview.nativelibs.NativeLibs.setAltPath(libFile.getAbsolutePath());
        if (!com.wifiview.nativelibs.NativeLibs.isLoaded()) {
            log("本机没有内置取流库，正在从已安装的原版 App 里提取 …");
            ioExec.execute(() -> {
                java.io.File f = LibProvider.autoExtractFromInstalledApp(this);
                boolean loaded = false;
                if (f != null) {
                    com.wifiview.nativelibs.NativeLibs.setAltPath(f.getAbsolutePath());
                    loaded = com.wifiview.nativelibs.NativeLibs.retryLoad();
                }
                final boolean ok = loaded;
                main.post(() -> {
                    if (ok) {
                        log("已从本机安装包提取取流库并加载（" + libFile.length() + " 字节）");
                        toast("取流库已就绪");
                    } else {
                        log("没自动找到取流库：可以在「设备 → 导入取流库」里选 .so 或原版 APK");
                    }
                });
            });
        }

        finder = new DeviceFinder();
        wifiConnector = new WifiConnector(this);
        wifiManager = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);

        findViewById(R.id.btnScan).setOnClickListener(v -> scanDevices());
        findViewById(R.id.btnWifi).setOnClickListener(v -> showWifiList());
        findViewById(R.id.btnStop).setOnClickListener(v -> {
            stopPreview();
            stopRecording();
            setStatus("已停止");
        });
        findViewById(R.id.btnPhoto).setOnClickListener(v -> takePhoto());
        findViewById(R.id.btnRecord).setOnClickListener(v -> toggleRecord());
        findViewById(R.id.btnDevice).setOnClickListener(v -> showDeviceMenu());

        requestPerms();
        log("IP 默认 " + ipEdit.getText() + "（原版 Apps.gIpAddr 就是 192.168.0.10）");
    }

    // ---------------- 权限 ----------------

    private void requestPerms() {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) addIfMissing(need, Manifest.permission.NEARBY_WIFI_DEVICES);
        else addIfMissing(need, Manifest.permission.ACCESS_FINE_LOCATION);

        if (Build.VERSION.SDK_INT >= 31) {
            addIfMissing(need, Manifest.permission.BLUETOOTH_SCAN);
            addIfMissing(need, Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            addIfMissing(need, Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT <= 28) addIfMissing(need, Manifest.permission.WRITE_EXTERNAL_STORAGE);
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ);
    }

    private void addIfMissing(List<String> list, String p) {
        if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED && !list.contains(p)) list.add(p);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        boolean allGranted = permissions.length > 0;
        for (int i = 0; i < permissions.length && i < grantResults.length; i++) {
            boolean ok = grantResults[i] == PackageManager.PERMISSION_GRANTED;
            if (!ok) allGranted = false;
            log((ok ? "已授权 " : "被拒绝 ") + permissions[i].substring(permissions[i].lastIndexOf('.') + 1));
        }
        if (allGranted && pendingScan) {
            pendingScan = false;
            log("权限已全部给到，自动开始扫描");
            scanDevices();
        }
    }

    // ---------------- 发现设备：照原版的前置检查 ----------------

    private void scanDevices() {
        results.removeAllViews();
        if (deviceEmpty != null) { deviceEmpty.setVisibility(View.VISIBLE); deviceEmpty.setText("扫描中…"); }
        seenMacs.clear();
        autoConnecting = false;

        DeviceFinder.Callback cb = new DeviceFinder.Callback() {
            @Override public void onBle(String name, String mac, String bssid, int rssi, boolean target, String rawHex) {
                if (!mac.isEmpty() && !seenMacs.add(mac)) return;   // 同一个设备只显示一次，不再往下摞
                String shown = name.isEmpty() ? "(无名)" : name;
                log("BLE " + shown + "  " + mac + "  " + rssi + "dBm  bssid=" + bssid + "  " + rawHex);
                if (!name.isEmpty() && results.getChildCount() < 30) {
                    addResult(shown + (bssid == null ? "" : "  [" + bssid + "]"),
                            () -> connectTo(shown, bssid));
                }
                if (target && !autoConnecting) {
                    autoConnecting = true;
                    log("命中 JesHome，按原版逻辑自动连接…");
                    if (bssid != null) connectTo(name, bssid);
                    else { log("广播里没解析出 BSSID，只能按 SSID 连"); connectTo(name, null); }
                }
            }
            @Override public void onLog(String line) { log(line); }
            @Override public void onDone() { setStatus("扫描结束"); }
        };

        if (!finder.hasScanPermission(this, cb)) { pendingScan = true; requestPerms(); return; }
        if (!finder.bluetoothReady(this, cb)) {
            startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2);
            return;
        }
        if (!finder.wifiReady(this, cb)) {
            toast("请先打开 WiFi");
            startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
            return;
        }
        if (!finder.locationReady(this, cb)) {
            new AlertDialog.Builder(this)
                    .setTitle("需要打开定位")
                    .setMessage("蓝牙扫描在多数机型上要求系统定位服务处于开启状态。原版这里也会直接弹窗要求打开 GPS。")
                    .setPositiveButton("去打开", (d, w) ->
                            startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)))
                    .setNeutralButton("仍然扫描", (d, w) -> {
                        setStatus("正在扫描 BLE …");
                        finder.start(this, 20_000, cb);
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }

        setStatus("正在扫描 BLE …");
        finder.start(this, 20_000, cb);
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private void chooseLib() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, 4);
        } catch (Exception e) {
            toast("这台机器没有文件选择器");
        }
    }

    private void importLib(final android.net.Uri uri) {
        ioExec.execute(() -> {
            java.io.File tmp = new java.io.File(getCacheDir(), "import.tmp");
            try {
                java.io.InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) throw new java.io.IOException("读不到文件");
                java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.close();
                in.close();

                java.io.File lib = LibProvider.targetFile(this);
                boolean ok = LibProvider.extractFromZip(tmp, lib);   // 给的是 APK/zip
                if (!ok || lib.length() == 0) {                       // 给的是单个 .so
                    java.io.FileOutputStream os = new java.io.FileOutputStream(lib);
                    java.io.InputStream is = new java.io.FileInputStream(tmp);
                    while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                    os.close();
                    is.close();
                    ok = lib.length() > 0;
                }
                tmp.delete();

                com.wifiview.nativelibs.NativeLibs.setAltPath(lib.getAbsolutePath());
                boolean loaded = ok && com.wifiview.nativelibs.NativeLibs.retryLoad();
                log("导入 " + lib.length() + " 字节 -> 加载" + (loaded ? "成功" : "失败"));
                final boolean l = loaded;
                main.post(() -> {
                    toast(l ? "取流库已加载" : "加载失败：确认是 libmlcamera-2.5.so 或含它的 APK");
                    if (l && !previewing) startPreview();
                });
            } catch (Exception e) {
                log("导入失败：" + e);
                main.post(() -> toast("导入失败：" + e.getMessage()));
            }
        });
    }

    private void addResult(String text, Runnable onClick) {
        main.post(() -> {
            Button b = new Button(this);
            b.setText(text);
            b.setTextSize(13);
            b.setTextColor(0xFFE8EEF6);
            b.setAllCaps(false);
            b.setGravity(android.view.Gravity.CENTER_VERTICAL | android.view.Gravity.START);
            b.setPadding(dp(16), dp(13), dp(16), dp(13));
            b.setBackgroundResource(R.drawable.bg_item);
            b.setStateListAnimator(null);
            b.setMinHeight(0);
            b.setMinWidth(0);
            b.setOnClickListener(v -> onClick.run());
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(8);
            results.addView(b, lp);
            if (deviceEmpty != null) deviceEmpty.setVisibility(View.GONE);
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 2 && resultCode == RESULT_OK) scanDevices();
        if (requestCode == 4 && resultCode == RESULT_OK && data != null && data.getData() != null) {
            importLib(data.getData());
        }
    }

    // ---------------- WiFi 列表（原版没有，这里只作为兜底） ----------------

    private void showWifiList() {
        if (wifiManager == null || !wifiManager.isWifiEnabled()) {
            toast("WiFi 没开");
            return;
        }
        if (Build.VERSION.SDK_INT < 33
                && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPerms();
            return;
        }
        log("扫描 WiFi …");
        IntentFilter f = new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
        if (wifiReceiver != null) unregisterReceiver(wifiReceiver);
        wifiReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                try { unregisterReceiver(this); } catch (Exception ignored) {}
                wifiReceiver = null;
                List<android.net.wifi.ScanResult> list;
                try {
                    list = wifiManager.getScanResults();
                } catch (SecurityException e) {
                    log("getScanResults 被拒：" + e.getMessage());
                    return;
                }
                if (list == null) list = Collections.emptyList();
                list.sort((a, b) -> Integer.compare(b.level, a.level));
                List<String> names = new ArrayList<>();
                List<String[]> data = new ArrayList<>();
                for (android.net.wifi.ScanResult r : list) {
                    String ssid = r.SSID == null ? "" : r.SSID.replace("\"", "");
                    if (ssid.isEmpty()) continue;
                    names.add(ssid + "  " + r.level + "dBm");
                    data.add(new String[]{ssid, r.BSSID});
                }
                names.add("手动输入 SSID…");
                log("WiFi 扫到 " + (names.size() - 1) + " 个");
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("选择设备热点")
                        .setItems(names.toArray(new String[0]), (d, which) -> {
                            if (which == names.size() - 1) manualSsid();
                            else connectTo(data.get(which)[0], data.get(which)[1]);
                        })
                        .show();
            }
        };
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(wifiReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(wifiReceiver, f);
        }
        boolean started = wifiManager.startScan();
        log("startScan 返回 " + started);
        main.postDelayed(() -> {
            if (wifiReceiver != null) {
                try { unregisterReceiver(wifiReceiver); } catch (Exception ignored) {}
                wifiReceiver = null;
                log("等不到扫描结果，可能是系统限流，进系统 WiFi 设置里看一下");
            }
        }, 6000);
    }

    private void manualSsid() {
        EditText e = new EditText(this);
        e.setHint("设备热点 SSID，例如 JesHome-P1");
        new AlertDialog.Builder(this)
                .setTitle("手动连接")
                .setView(e)
                .setPositiveButton("连接", (d, w) -> connectTo(e.getText().toString().trim(), null))
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------------- 连接 ----------------

    /** BLE 名字不一定等于热点 SSID，能用 BSSID 反查出真实 SSID 就用真实值。 */
    private String resolveSsid(String fallback, String bssid) {
        if (bssid == null || wifiManager == null) return fallback;
        try {
            List<android.net.wifi.ScanResult> list = wifiManager.getScanResults();
            if (list != null) {
                for (android.net.wifi.ScanResult r : list) {
                    if (bssid.equalsIgnoreCase(r.BSSID) && r.SSID != null && !r.SSID.isEmpty()) {
                        String s = r.SSID.replace("\"", "");
                        if (!s.equals(fallback)) log("BSSID 对应的真实 SSID 是 " + s);
                        return s;
                    }
                }
            }
        } catch (Exception ignored) {}
        return fallback;
    }

    private void connectTo(String ssid, String bssid) {
        finder.stop();                      // 一开始连就停止扫描，避免列表继续增长
        final String targetSsid = resolveSsid(ssid, bssid);
        ssid = targetSsid;
        setStatus("连接 " + ssid + " …");
        log("requestNetwork ssid=" + ssid + " bssid=" + bssid);
        wifiConnector.connect(ssid, bssid, new WifiConnector.Callback() {
            @Override public void onConnected(android.net.Network network) {
                log("WiFi 已连接 " + (network == null ? "" : network.toString()));
                setStatus("已连接 " + targetSsid);
                wifiConnector.bindToWifi();
                logGateway();
                setStatus("已连接，正在探测设备地址 …");
                ioExec.execute(() -> {
                    String ip = discoverDeviceIp();
                    deviceIp = ip;
                    main.post(() -> {
                        ipEdit.setText(ip);
                        log("设备地址 = " + ip);
                        main.postDelayed(MainActivity.this::startPreview, 500);
                        ioExec.execute(() -> diagnose(ip));
                    });
                });
            }
            @Override public void onFailed(String message) {
                log("连接失败：" + message);
                setStatus("连接失败：" + message);
                autoConnecting = false;
            }
            @Override public void onRetry(String label) {
                log("系统没连上，改用「" + label + "」再试一次，弹窗请点“连接”");
                setStatus("重试：" + label);
            }
        });
    }

    /** 先按原厂 so 的 UDP 广播探测，再退回网关/TCP 端口扫描。 */
    private String discoverDeviceIp() {
        try {
            String ip = com.wifiview.nativelibs.NativeLibs.nativeCmdSendBroadcastGetIp();
            log("原厂广播探测 -> " + ip);
            if (ip != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("(\\d{1,3}(?:\\.\\d{1,3}){3})").matcher(ip);
                if (m.find()) {
                    String found = m.group(1);
                    if (probeHost(found)) return found;
                    log("广播返回 " + found + " 但端口没开，继续扫描");
                }
            }
        } catch (Throwable t) {
            log("广播探测异常：" + t);
        }
        String gw = null;
        try {
            DhcpInfo d = wifiManager.getDhcpInfo();
            if (d != null && d.gateway != 0) gw = intToIp(d.gateway);
        } catch (Exception ignored) {}
        if (gw != null && probeHost(gw)) return gw;

        String self = null;
        try {
            DhcpInfo d = wifiManager.getDhcpInfo();
            if (d != null && d.ipAddress != 0) self = intToIp(d.ipAddress);
        } catch (Exception ignored) {}
        if (self != null) {
            String prefix = self.substring(0, self.lastIndexOf('.') + 1);
            log("扫描网段 " + prefix + "0/24 的 8032/7060 端口 …");
            final String pfx = prefix;
            final java.util.concurrent.atomic.AtomicReference<String> hit =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.List<Thread> ts = new java.util.ArrayList<>();
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(254);
            for (int i = 1; i < 255; i++) {
                final int host = i;
                Thread t = new Thread(() -> {
                    try {
                        if (hit.get() == null) {
                            String cand = pfx + host;
                            if (probeHost(cand)) hit.compareAndSet(null, cand);
                        }
                    } finally { latch.countDown(); }
                });
                t.setDaemon(true); ts.add(t); t.start();
            }
            try { latch.await(6, java.util.concurrent.TimeUnit.SECONDS); } catch (Exception ignored) {}
            String found = hit.get();
            if (found != null) { log("扫描命中 " + found); return found; }
            log("网段扫描没命中，仍用 192.168.0.10");
        }
        return "192.168.0.10";
    }

    /** 连上之后把端口/命令通道实测一遍，日志面板能看到到底哪一步不通。 */
    private void diagnose(String host) {
        for (int port : new int[]{8032, 7060, 50000, 8080, 80}) {
            Socket s = new Socket();
            try {
                long t0 = android.os.SystemClock.elapsedRealtime();
                s.connect(new InetSocketAddress(host, port), 700);
                log("TCP " + host + ":" + port + " 可连 " + (android.os.SystemClock.elapsedRealtime() - t0) + "ms");
                if (port == 8032 || port == 7060) {
                    try {
                        s.setSoTimeout(600);
                        byte[] b = new byte[64];
                        int n = s.getInputStream().read(b);
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < Math.min(Math.max(n, 0), 12); i++) sb.append(String.format("%02x ", b[i]));
                        log("  首包 " + n + "B " + sb);
                    } catch (Exception e) {
                        log("  首包没读到：" + e.getClass().getSimpleName());
                    }
                }
            } catch (Exception e) {
                log("TCP " + host + ":" + port + " 不通（" + e.getClass().getSimpleName() + "）");
            } finally {
                try { s.close(); } catch (Exception ignored) {}
            }
        }
        try {
            int[] b = com.wifiview.nativelibs.NativeLibs.nativeCmdGetBattery2(host);
            log("原生取电量 -> " + (b == null ? "null" : ("[" + b[0] + "," + b[1] + "]")));
        } catch (Throwable t) {
            log("原生取电量异常：" + t);
        }
        try {
            long ver = com.wifiview.nativelibs.NativeLibs.nativeCmdGetRemoteVersion(host);
            log("原生取版本 -> " + ver);
        } catch (Throwable t) {
            log("原生取版本异常：" + t);
        }
        try {
            log("原生库版本 " + com.wifiview.nativelibs.NativeLibs.libMLGetVersion());
        } catch (Throwable ignored) {}
    }

    private boolean probeHost(String ip) {
        for (int port : new int[]{8032, 7060, 8080, 80}) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(ip, port), 300);
                return true;
            } catch (Exception ignored) {
            } finally {
                try { s.close(); } catch (Exception ignored) {}
            }
        }
        return false;
    }

    private void logGateway() {
        try {
            DhcpInfo d = wifiManager.getDhcpInfo();
            if (d != null) log("网关 " + intToIp(d.gateway) + "，本机 " + intToIp(d.ipAddress));
        } catch (Exception ignored) {}
    }

    private static String intToIp(int i) {
        return (i & 0xff) + "." + ((i >> 8) & 0xff) + "." + ((i >> 16) & 0xff) + "." + ((i >> 24) & 0xff);
    }

    // ---------------- 取流 ----------------

    private static final class Attempt {
        final boolean rtsp;
        final int port;
        final String label;
        Attempt(boolean rtsp, int port, String label) {
            this.rtsp = rtsp; this.port = port; this.label = label;
        }
    }

    private void startPreview() {
        stopPreview();
        final String host = ipEdit.getText().toString().trim();
        if (host.isEmpty()) { toast("填设备 IP"); return; }
        previewing = true;
        nativeFallbackStarted = false;
        frameCount.set(0);
        setStatus("启动原厂取流 " + host + " …");
        log("取流：先用原厂 libmlcamera-2.5.so（原版走的就是这条）");

        nativePreview = new NativePreview(new NativePreview.Listener() {
            @Override public void onFrame(byte[] jpeg, Bitmap bitmap, int format) {
                if (jpeg != null) lastJpeg = jpeg;
                lastBitmap = bitmap;
                lastW = bitmap.getWidth();
                lastH = bitmap.getHeight();
                int n = frameCount.incrementAndGet();
                if (n == 1) {
                    if (previewHint != null) main.post(() -> previewHint.setVisibility(View.GONE));
                    log("原生库出第一帧 " + lastW + "×" + lastH + "  format=" + format);
                    setStatus("画面 " + lastW + "×" + lastH + "（原厂库）");
                }
                Mp4Recorder r = recorder;
                if (r != null && r.isRecording()) r.push(bitmap.copy(Bitmap.Config.ARGB_8888, false));
                preview.setBitmap(bitmap);
            }
            @Override public void onLog(String line) { log(line); }
            @Override public void onFormat(int w, int h, int format) { lastW = w; lastH = h; }
            @Override public void onFailed(String reason) {
                log("原生取流失败：" + reason);
                startNetworkFallback(host);
            }
        });
        nativePreview.start(host);
        startKeepAlive(host);

        main.postDelayed(() -> {
            if (previewing && frameCount.get() == 0) {
                log("原生库 9 秒没出画面，转端口探测兜底");
                startNetworkFallback(host);
            }
        }, 9000);
    }

    /** 原厂库不行时才走这里：探端口 + RTSP/TCP 试流。 */
    private void startNetworkFallback(final String host) {
        if (!previewing || nativeFallbackStarted) return;
        nativeFallbackStarted = true;
        NativePreview np = nativePreview;
        nativePreview = null;
        if (np != null) ioExec.execute(np::stop);   // stopPreview 可能阻塞，别卡 UI

        setStatus("探测 " + host + " …");
        log("端口探测兜底…");
        ioExec.execute(() -> {
            int[] ports = {554, 7060, 8032, 80, 8080, 50000};
            List<Integer> open = new ArrayList<>();
            for (int p : ports) {
                if (probe(host, p)) { open.add(p); log("端口开放 " + p); }
            }
            if (open.isEmpty()) log("常见端口全不通：先确认连的是设备热点、IP 对不对");
            main.post(() -> {
                buildAttempts(open);
                tryAttempt(host, 0);
            });
        });
    }

    private boolean probe(String host, int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), 700);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void buildAttempts(List<Integer> open) {
        attemptList.clear();
        if (open.isEmpty()) {
            attemptList.add(new Attempt(true, 554, "RTSP 554"));
            attemptList.add(new Attempt(false, 7060, "TCP 7060"));
            attemptList.add(new Attempt(false, 8032, "TCP 8032"));
            return;
        }
        for (int p : open) {
            attemptList.add(new Attempt(true, p, "RTSP " + p));
            attemptList.add(new Attempt(false, p, "TCP " + p));
        }
        if (attemptList.size() > 8) attemptList.subList(8, attemptList.size()).clear();
    }

    private void tryAttempt(String host, int index) {
        if (!previewing) return;
        if (index >= attemptList.size()) {
            setStatus("取流失败");
            log("所有方式都没出画面。可以把原版 App 连上后抓包，看真正的 URL/端口，再改 attemptList");
            return;
        }
        Attempt a = attemptList.get(index);
        setStatus("尝试 " + a.label + " …");
        log("尝试 " + a.label);
        final int startCount = frameCount.get();
        new Thread(() -> {
            try {
                MjpegStream s = a.rtsp ? new RtspMjpegClient() : new TcpJpegClient(false);
                s.start(host, a.port, "/live", frameListener);
                stream = s;
                main.postDelayed(() -> {
                    if (previewing && frameCount.get() == startCount) {
                        try { s.stop(); } catch (Exception ignored) {}
                        if (stream == s) stream = null;
                        tryAttempt(host, index + 1);
                    }
                }, 5000);
            } catch (Exception e) {
                log(a.label + " 失败: " + e.getMessage());
                main.post(() -> tryAttempt(host, index + 1));
            }
        }, "stream-start").start();
    }

    private final MjpegStream.Listener frameListener = new MjpegStream.Listener() {
        @Override public void onJpeg(byte[] jpeg, int width, int height) {
            lastJpeg = jpeg;
            lastW = width;
            lastH = height;
            frameCount.incrementAndGet();
            if (frameCount.get() == 1) log("收到第一帧 " + jpeg.length + " 字节");
            if (!decoding.compareAndSet(false, true)) return;
            decodeExec.execute(() -> {
                try {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inPreferredConfig = Bitmap.Config.ARGB_8888;
                    Bitmap b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
                    if (b == null) { log("JPEG 解码失败"); return; }
                    Mp4Recorder r = recorder;
                    if (r != null && r.isRecording()) r.push(b.copy(Bitmap.Config.ARGB_8888, false));
                    lastBitmap = b;
                    preview.setBitmap(b);
                    if (frameCount.get() == 1) setStatus("画面 " + b.getWidth() + "×" + b.getHeight());
                } finally {
                    decoding.set(false);
                }
            });
        }
        @Override public void onError(String message) { log(message); }
    };

    private void startKeepAlive(final String host) {
        stopKeepAlive();
        keepAliveRunning = true;
        keepAliveThread = new Thread(() -> {
            while (keepAliveRunning) {
                try { com.wifiview.nativelibs.NativeLibs.nativeCmdGetRemoteKey(host); }
                catch (Throwable ignored) {}
                try { Thread.sleep(200); } catch (InterruptedException e) { return; }
            }
        }, "keepalive");
        keepAliveThread.setDaemon(true);
        keepAliveThread.start();
    }

    private void stopKeepAlive() {
        keepAliveRunning = false;
        Thread t = keepAliveThread;
        keepAliveThread = null;
        if (t != null) t.interrupt();
    }

    private void stopPreview() {
        previewing = false;
        stopKeepAlive();
        NativePreview np = nativePreview;
        nativePreview = null;
        if (np != null) new Thread(np::stop, "native-stop").start();
        MjpegStream s = stream;
        stream = null;
        if (s != null) s.stop();
        preview.clear();
    }

    // ---------------- 拍照 / 录像 ----------------

    private void takePhoto() {
        byte[] jpeg = lastJpeg;
        Bitmap bmp = lastBitmap;
        if (bmp != null && bmp.isRecycled()) bmp = null;
        if (jpeg == null && bmp == null) { toast("还没有画面"); return; }
        final Bitmap photoBmp = bmp;
        ioExec.execute(() -> {
            try {
                byte[] data = jpeg;
                if (data == null) {
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    photoBmp.compress(Bitmap.CompressFormat.JPEG, 95, bos);
                    data = bos.toByteArray();
                }
                String path = PhotoSaver.save(this, data);
                main.post(() -> toast("已保存 " + path));
            } catch (Exception e) {
                main.post(() -> toast("保存失败：" + e.getMessage()));
            }
        });
    }

    private void toggleRecord() {
        if (recorder != null && recorder.isRecording()) { stopRecording(); return; }
        byte[] jpeg = lastJpeg;
        if (jpeg == null) { toast("还没有画面"); return; }
        Bitmap b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        if (b == null) { toast("当前帧解码失败"); return; }
        try {
            recorder = new Mp4Recorder();
            recorder.start(this, b);
            recorder.push(b);
            ((Button) findViewById(R.id.btnRecord)).setText("停止录像");
            setStatus("录像中…");
        } catch (Exception e) {
            recorder = null;
            toast("录像启动失败：" + e.getMessage());
        }
    }

    private void stopRecording() {
        Mp4Recorder r = recorder;
        recorder = null;
        ((Button) findViewById(R.id.btnRecord)).setText(getString(R.string.btn_record));
        if (r == null) return;
        ioExec.execute(() -> {
            String path = r.stopAndPublish();
            main.post(() -> {
                if (path != null) { setStatus("已保存 " + path); toast("视频已保存"); }
                else setStatus("录像失败（没收到帧）");
            });
        });
    }

    // ---------------- 设备指令 ----------------

    private void showDeviceMenu() {
        String[] items = {"分辨率 640×480", "分辨率 1280×720", "分辨率 1920×1080", "读取电量", "重启设备", "重新探测设备 IP", "导入取流库 (.so / APK)"};
        new AlertDialog.Builder(this)
                .setTitle("设备")
                .setItems(items, (d, which) -> runCommand(which))
                .show();
    }

    private void runCommand(int which) {
        if (which == 6) {
            chooseLib();
            return;
        }
        if (which == 5) {
            ioExec.execute(() -> {
                String ip = discoverDeviceIp();
                deviceIp = ip;
                main.post(() -> { ipEdit.setText(ip); toast("设备 IP：" + ip); });
            });
            return;
        }
        final String host = ipEdit.getText().toString().trim();
        ioExec.execute(() -> {
            DeviceControl c = new DeviceControl(host, DeviceControl.PORT);
            try {
                switch (which) {
                    case 0: c.setResolution(640, 480, 1); break;
                    case 1: c.setResolution(1280, 720, 1); break;
                    case 2: c.setResolution(1920, 1080, 1); break;
                    case 3: {
                        String text = null;
                        try {
                            int[] b = com.wifiview.nativelibs.NativeLibs.nativeCmdGetBattery2(host);
                            if (b != null && b.length >= 2 && b[0] > 0 && b[1] >= 0) {
                                text = "电量 " + b[1] + "%";
                            }
                        } catch (Throwable ignored) {}
                        if (text == null) {
                            try {
                                byte[] r = c.exec(0x63, new byte[0]);
                                if (r.length >= 1) text = "电量 " + (r[0] & 0xff) + "%";
                            } catch (Exception ignored) {}
                        }
                        final String t = text == null ? "读不到电量" : text;
                        main.post(() -> toast(t));
                        break;
                    }
                    case 4: c.reboot(); break;
                    case 5: break;
                    case 6: break;
                }
                if (which != 3) main.post(() -> toast("指令已发送"));
            } catch (Exception e) {
                main.post(() -> toast("指令失败：" + e.getMessage()));
            } finally {
                c.close();
            }
        });
    }

    // ---------------- 杂项 ----------------

    private void setStatus(String s) {
        main.post(() -> status.setText(s));
    }

    private void toast(String s) {
        main.post(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show());
    }

    private void log(String s) {
        String t = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        main.post(() -> logView.append(t + "  " + s + "\n"));
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        previewing = false;
        if (stream != null) stream.stop();
        if (recorder != null) recorder.stopAndPublish();
        finder.stop();
        wifiConnector.disconnect();
        if (wifiReceiver != null) {
            try { unregisterReceiver(wifiReceiver); } catch (Exception ignored) {}
            wifiReceiver = null;
        }
        decodeExec.shutdownNow();
        ioExec.shutdownNow();
    }
}