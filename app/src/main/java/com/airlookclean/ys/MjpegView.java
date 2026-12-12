package com.airlookclean.ys;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.widget.ImageView;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 画面显示控件。
 *
 * 以前是 SurfaceView + 子线程 lockCanvas()，在 ScrollView 里部分机型拿不到有效 Surface，
 * 表现就是“帧收到了、录像也能录，但屏幕上全黑”。改成普通 ImageView + 主线程 setImageBitmap，
 * 没有任何 Surface 生命周期问题，最多丢帧。
 */
public class MjpegView extends ImageView {

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicReference<Bitmap> latest = new AtomicReference<>();
    private final AtomicBoolean scheduled = new AtomicBoolean(false);

    public MjpegView(Context c) { super(c); init(); }
    public MjpegView(Context c, AttributeSet a) { super(c, a); init(); }
    public MjpegView(Context c, AttributeSet a, int d) { super(c, a, d); init(); }

    private void init() {
        setScaleType(ScaleType.CENTER_CROP);
        setBackgroundColor(0xff000000);
        setKeepScreenOn(true);
    }

    /** 解码线程调用：只保留最新帧，UI 忙的时候自动丢帧。 */
    public void setBitmap(Bitmap b) {
        if (b == null) return;
        latest.set(b);
        if (scheduled.compareAndSet(false, true)) main.post(this::flush);
    }

    private void flush() {
        scheduled.set(false);
        Bitmap b = latest.getAndSet(null);
        if (b != null) setImageBitmap(b);
    }

    public void clear() {
        latest.set(null);
        main.post(() -> setImageDrawable(null));
    }
}
