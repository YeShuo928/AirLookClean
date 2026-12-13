package com.airlookclean.ys;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.SystemClock;

import com.wifiview.nativelibs.NativeLibs;
import com.wifiview.nativelibs.StreamSelf;

/**
 * 直接用原厂 libmlcamera-2.5.so 取流，流程和原版 StreamSelf.startStream() 一致：
 *
 *   nativeCreateCamera(ip)
 *   nativeStartPreviewOpcom(ptr, 7060, 8032)
 *   循环 nativeGetVideoFormat 直到 format > 0
 *     format == 1 (MJPEG)：循环 nativeGetFrameBuffer → BitmapFactory.decodeByteArray
 *     format == 4 (YUYV) ：循环 nativeYUV2ABGR 画进 Bitmap
 *   nativeStopPreview / nativeDestroyCamera
 *
 * 设备 IP 和端口都是原版的默认值（Apps.gIpAddr = 192.168.0.10）。
 */
public class NativePreview {

    public interface Listener {
        /** jpeg 在 MJPEG 模式下是原始帧（可直接存盘），YUYV 模式下为 null。 */
        void onFrame(byte[] jpeg, Bitmap bitmap, int format);

        void onLog(String line);

        void onFormat(int width, int height, int format);

        void onFailed(String reason);
    }

    private static final long FORMAT_TIMEOUT_MS = 8000;
    private static final int MAX_EMPTY_FRAMES = 1200; // 5ms × 1200 ≈ 6 秒

    private final Listener listener;
    private volatile boolean running;
    private volatile NativeLibs lib;
    private Thread thread;

    public NativePreview(Listener listener) {
        this.listener = listener;
    }

    public boolean isRunning() {
        return running;
    }

    public void start(final String ip) {
        if (running) return;
        running = true;
        thread = new Thread(() -> loop(ip), "native-preview");
        thread.start();
    }

    public void stop() {
        running = false;
        // 如果就是取流线程自己在调（失败回调里），交给 loop 的 finally 收尾，避免重复 stop/destroy
        if (Thread.currentThread() == thread) return;
        NativeLibs l = lib;
        if (l != null) {
            try {
                l.stopPreview();
            } catch (Throwable ignored) {
            }
        }
    }

    private void loop(String ip) {
        try {
            if (!NativeLibs.isLoaded()) {
                fail("没有取流库：设备 → 导入取流库 (.so / APK)");
                return;
            }
            lib = new NativeLibs(ip);
            long ptr = lib.getPtr();
            listener.onLog("原生库 mlcamera-2.5 已加载，nativeCreateCamera(" + ip + ") ptr=" + ptr);
            if (ptr == 0) {
                fail("nativeCreateCamera 返回 0");
                return;
            }

            boolean started = lib.startPreview();
            listener.onLog("nativeStartPreviewOpcom(7060/8032) -> " + started);
            if (!started) {
                fail("原生库启动预览失败");
                return;
            }

            StreamSelf.VideoParams p = new StreamSelf.VideoParams();
            long t0 = SystemClock.elapsedRealtime();
            while (running && p.video_format <= 0
                    && SystemClock.elapsedRealtime() - t0 < FORMAT_TIMEOUT_MS) {
                lib.getVideoFormat(p);
                if (p.video_format > 0) break;
                SystemClock.sleep(100);
            }
            if (!running) return;
            if (p.video_format <= 0) {
                fail("8 秒内没拿到视频格式（设备没推流 / IP 或端口不对）");
                return;
            }

            listener.onLog("视频格式 format=" + p.video_format + "  " + p.video_width + "×" + p.video_height
                    + "，帧率 " + lib.getVideoFrameRate());
            listener.onFormat(p.video_width, p.video_height, p.video_format);

            if (p.video_format == NativeLibs.FORMAT_VIDEO_YUYV) {
                loopYuyv(p);
            } else {
                loopMjpeg();
            }
        } catch (Throwable t) {
            fail(t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            NativeLibs l = lib;
            lib = null;
            if (l != null) {
                try {
                    l.stopPreview();
                } catch (Throwable ignored) {
                }
                try {
                    l.destoryCamera();
                } catch (Throwable ignored) {
                }
            }
            running = false;
        }
    }

    private void loopMjpeg() {
        int empty = 0;
        while (running) {
            byte[] jpg = lib.getOneFrameBuffer();
            if (jpg == null) {
                if (++empty >= MAX_EMPTY_FRAMES) {
                    fail("连续 6 秒没有帧（连上了但没数据）");
                    return;
                }
                SystemClock.sleep(5);
                continue;
            }
            empty = 0;
            Bitmap bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
            if (bmp == null) {
                SystemClock.sleep(5);
                continue;
            }
            listener.onFrame(jpg, bmp, NativeLibs.FORMAT_VIDEO_MJPEG);
        }
    }

    private void loopYuyv(StreamSelf.VideoParams p) {
        int w = Math.max(2, p.video_width);
        int h = Math.max(2, p.video_height);
        Bitmap reusable = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        while (running) {
            int r = lib.drawYUV2ARGB(reusable);
            if (r <= 0) {
                SystemClock.sleep(5);
                if (r <= 5575 && r > 0) {
                    listener.onLog("YUYV 返回 " + r + "（可能是密码错误帧）");
                }
                continue;
            }
            // 渲染线程会回收上一帧，所以这里必须交出去一份拷贝
            Bitmap copy = reusable.copy(Bitmap.Config.ARGB_8888, false);
            if (copy != null) listener.onFrame(null, copy, NativeLibs.FORMAT_VIDEO_YUYV);
            SystemClock.sleep(20);
        }
    }

    private void fail(String reason) {
        if (running) listener.onFailed(reason);
        running = false;
    }
}