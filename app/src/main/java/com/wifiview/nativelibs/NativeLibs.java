package com.wifiview.nativelibs;

/**
 * 原厂 libmlcamera-2.5.so 的 Java 侧声明。
 *
 * 这个类名/包名/方法名必须和原版一模一样：so 用的是静态 JNI 注册
 * （导出符号 Java_com_wifiview_nativelibs_NativeLibs_xxx），改个包名就找不到函数了。
 * 所以这里只声明取流用得到的几个方法，其余（AVI 录制、对焦、UVC 等）没有用到就不声明。
 */
public class NativeLibs {

    public static final int ML_PORT_SERIES3 = 8032;
    public static final int ML_PORT_SERIES5 = 7060;
    public static final short FORMAT_VIDEO_MJPEG = 1;
    public static final short FORMAT_VIDEO_YUYV = 4;

    /** 库里内置的 so 加载失败时，从这个绝对路径再试一次（用户自己导入的取流库）。 */
    private static volatile String sAltPath;
    private static volatile boolean sLoaded;

    static {
        sLoaded = load();
    }

    /** 必须在任何 native 方法被调用之前设置（MainActivity.onCreate 里）。 */
    public static void setAltPath(String path) {
        sAltPath = path;
    }

    public static boolean isLoaded() {
        return sLoaded;
    }

    /** 用户导入取流库之后再重试加载。 */
    public static boolean retryLoad() {
        if (!sLoaded) sLoaded = load();
        return sLoaded;
    }

    private static boolean load() {
        try {
            System.loadLibrary("mlcamera-2.5");
            return true;
        } catch (Throwable ignored) {
        }
        String alt = sAltPath;
        if (alt != null) {
            try {
                System.load(alt);
                return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private long mNativePtr;

    public NativeLibs(String ip) {
        this.mNativePtr = nativeCreateCamera(ip);
    }

    public long getPtr() {
        return mNativePtr;
    }

    public boolean startPreview() {
        return nativeStartPreviewOpcom(this.mNativePtr, ML_PORT_SERIES5, ML_PORT_SERIES3);
    }

    public void stopPreview() {
        nativeStopPreview(this.mNativePtr);
    }

    public void destoryCamera() {
        nativeDestroyCamera(this.mNativePtr);
        this.mNativePtr = 0L;
    }

    /** MJPEG 时返回一帧完整 JPEG；没有新帧返回 null。 */
    public byte[] getOneFrameBuffer() {
        return nativeGetFrameBuffer(this.mNativePtr);
    }

    /** 把内部 YUYV 缓冲画进 Bitmap，返回 >0 表示成功。 */
    public int drawYUV2ARGB(android.graphics.Bitmap bitmap) {
        return nativeYUV2ABGR(this.mNativePtr, bitmap);
    }

    /** 轮询直到 video_format > 0，同时填好宽高。 */
    public int getVideoFormat(StreamSelf.VideoParams params) {
        return nativeGetVideoFormat(this.mNativePtr, params);
    }

    public int getVideoFrameRate() {
        return nativeGetVideoFrameRate(this.mNativePtr);
    }

    public static native String libMLGetVersion();

    public static native byte[] nativeGetPassErrorBuf();

    public static native String nativeCmdGetBoardInfo(String ip);

    public static native long nativeCmdGetRemoteVersion(String ip);

    public static native int nativeCmdGetBattery(String ip);

    /** UDP 广播探测设备 IP，返回形如 "192.168.0.10" 的字符串，找不到返回空/空串。 */
    public static native String nativeCmdSendBroadcastGetIp();

    /** 老版本接口，返回 [状态, 电量百分比]，[0]>0 有效，[1]==-1 表示新设备。 */
    public static native int[] nativeCmdGetBattery2(String ip);

    /** 原版每 200ms 轮询一次，用于保活/取遥控按键。 */
    public static native int nativeCmdGetRemoteKey(String ip);

    private static native long nativeCreateCamera(String ip);

    private static native void nativeDestroyCamera(long ptr);

    private static native boolean nativeStartPreviewOpcom(long ptr, int portSeries5, int portSeries3);

    private static native void nativeStopPreview(long ptr);

    private static native byte[] nativeGetFrameBuffer(long ptr);

    private static native int nativeGetVideoFormat(long ptr, StreamSelf.VideoParams params);

    private static native int nativeGetVideoFrameRate(long ptr);

    private static native int nativeYUV2ABGR(long ptr, android.graphics.Bitmap bitmap);
}