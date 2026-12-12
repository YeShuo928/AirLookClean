package com.airlookclean.ys;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.MacAddress;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;

/**
 * 连设备热点。requestNetwork 的参数照原版 ConnectWifiUtils.connectByNew 抄：
 *   TRANSPORT_WIFI + capability 13/14 + WifiNetworkSpecifier(SSID, BSSID)，没有 removeCapability。
 *
 * 但原版有个坑：系统弹窗点了“连接”以后，如果 SSID 和 BSSID 有一个对不上，回调直接 onUnavailable，
 * 而且原版只请求一次。这里改成依次尝试 SSID+BSSID → 仅 BSSID → 仅 SSID，每一步 25 秒看门狗，
 * 这样名字和热点不完全一致时也能连上。
 */
public class WifiConnector {

    public interface Callback {
        void onConnected(Network network);
        void onFailed(String message);

        /** 上一种匹配方式失败，正在换下一种重试（系统会再弹一次窗）。 */
        void onRetry(String label);
    }

    private static final long STEP_TIMEOUT_MS = 25_000;

    private static final class Step {
        final String ssid;
        final String bssid;
        final String label;

        Step(String ssid, String bssid, String label) {
            this.ssid = ssid;
            this.bssid = bssid;
            this.label = label;
        }
    }

    private final Context ctx;
    private final ConnectivityManager cm;
    private final WifiManager wm;
    private final Handler main = new Handler(Looper.getMainLooper());

    private ConnectivityManager.NetworkCallback callback;
    private Runnable timeout;
    private int generation;

    public WifiConnector(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.cm = (ConnectivityManager) this.ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        this.wm = (WifiManager) this.ctx.getSystemService(Context.WIFI_SERVICE);
    }

    public void connect(String ssid, String bssid, Callback cb) {
        disconnect();
        if ((ssid == null || ssid.isEmpty()) && (bssid == null || bssid.isEmpty())) {
            cb.onFailed("SSID 为空");
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            connectLegacy(ssid, cb);
            return;
        }
        boolean validBssid = bssid != null && bssid.matches("([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}");
        List<Step> steps = new ArrayList<>();
        if (validBssid) {
            if (ssid != null && !ssid.isEmpty()) steps.add(new Step(ssid, bssid, "SSID+BSSID"));
            steps.add(new Step(null, bssid, "仅 BSSID"));
        }
        if (ssid != null && !ssid.isEmpty()) steps.add(new Step(ssid, null, "仅 SSID"));
        attempt(++generation, steps, 0, cb);
    }

    private void attempt(final int gen, final List<Step> steps, final int index, final Callback cb) {
        if (gen != generation) return;
        if (index >= steps.size()) {
            cb.onFailed("系统始终没连上。检查：热点是否还在、是否被别的手机占用、锁屏后重试一次");
            return;
        }
        final Step step = steps.get(index);
        if (index > 0) {
            cb.onRetry(step.label);   // 上一步失败，换一种匹配方式，系统会再弹一次窗
        }

        WifiNetworkSpecifier.Builder sb = new WifiNetworkSpecifier.Builder();
        try {
            if (step.ssid != null) sb.setSsid(step.ssid);
            if (step.bssid != null) sb.setBssid(MacAddress.fromString(step.bssid));
        } catch (Exception e) {
            attempt(gen, steps, index + 1, cb);
            return;
        }

        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(13)
                .addCapability(14)
                .setNetworkSpecifier(sb.build())
                .build();

        callback = new ConnectivityManager.NetworkCallback() {
            private boolean done;

            @Override public void onAvailable(Network network) {
                if (done || gen != generation) return;
                done = true;
                cancelWatchdog();
                try { cm.bindProcessToNetwork(network); } catch (Exception ignored) {}
                cb.onConnected(network);
            }

            @Override public void onUnavailable() {
                if (done || gen != generation) return;
                done = true;
                cancelWatchdog();
                unregister();
                attempt(gen, steps, index + 1, cb);
            }

            @Override public void onLost(Network network) {
                if (gen != generation) return;
                cb.onFailed("热点断开");
            }
        };
        try {
            cm.requestNetwork(request, callback);
        } catch (Exception e) {
            attempt(gen, steps, index + 1, cb);
            return;
        }

        timeout = () -> {
            if (gen != generation) return;
            try { cm.unregisterNetworkCallback(callback); } catch (Exception ignored) {}
            callback = null;
            attempt(gen, steps, index + 1, cb);
        };
        main.postDelayed(timeout, STEP_TIMEOUT_MS);
    }

    private void cancelWatchdog() {
        if (timeout != null) {
            main.removeCallbacks(timeout);
            timeout = null;
        }
    }

    private void unregister() {
        if (callback != null) {
            try { cm.unregisterNetworkCallback(callback); } catch (Exception ignored) {}
            callback = null;
        }
    }

    @SuppressWarnings("deprecation")
    private void connectLegacy(String ssid, Callback cb) {
        if (wm == null) { cb.onFailed("无 WiFi 服务"); return; }
        WifiConfiguration cfg = new WifiConfiguration();
        cfg.SSID = "\"" + ssid + "\"";
        cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
        cfg.hiddenSSID = true;
        int netId = wm.addNetwork(cfg);
        if (netId < 0) { cb.onFailed("添加网络失败"); return; }
        wm.disconnect();
        boolean ok = wm.enableNetwork(netId, true);
        wm.reconnect();
        if (ok) cb.onConnected(null); else cb.onFailed("连接失败");
    }

    /** 原版 bindNetworkToWiFi：按 TRANSPORT_WIFI 再绑一次，保证 socket 走设备热点。 */
    public void bindToWifi() {
        try {
            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            cm.requestNetwork(request, new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    try { cm.bindProcessToNetwork(network); } catch (Exception ignored) {}
                    try { cm.unregisterNetworkCallback(this); } catch (Exception ignored) {}
                }
            });
        } catch (Exception ignored) {}
    }

    public void disconnect() {
        generation++;
        cancelWatchdog();
        unregister();
        try { cm.bindProcessToNetwork(null); } catch (Exception ignored) {}
    }
}
