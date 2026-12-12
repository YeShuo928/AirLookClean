package com.airlookclean.ys;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 把 MJPEG 帧重新编码成 H.264 写进 MP4。
 * 原厂是 MJPEG→AVI（不重编码），但 AVI 在手机相册里经常打不开，这里换成标准 MP4。
 */
public class Mp4Recorder {

    private static final int FPS = 25;

    private MediaCodec encoder;
    private MediaMuxer muxer;
    private int trackIndex = -1;
    private boolean muxerStarted;
    private Thread thread;
    private volatile boolean running;
    private final ArrayBlockingQueue<Bitmap> queue = new ArrayBlockingQueue<>(3);

    private int width, height, colorFormat;
    private long frameIndex;
    private File tempFile;
    private Context appContext;

    private int[] argb;
    private byte[] yuv;

    public synchronized void start(Context ctx, Bitmap first) throws Exception {
        if (running) return;
        appContext = ctx.getApplicationContext();
        width = first.getWidth() & ~1;
        height = first.getHeight() & ~1;
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("bad frame size");

        MediaCodecInfo.CodecCapabilities caps;
        encoder = MediaCodec.createEncoderByType("video/avc");
        caps = encoder.getCodecInfo().getCapabilitiesForType("video/avc");
        boolean semi = false, planar = false;
        for (int c : caps.colorFormats) {
            if (c == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) semi = true;
            if (c == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) planar = true;
        }
        colorFormat = semi ? MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                : (planar ? MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
                : MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);

        MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", width, height);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, Math.min(12_000_000, width * height * 4));
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoder.start();

        tempFile = new File(appContext.getCacheDir(), "rec_" + System.currentTimeMillis() + ".mp4");
        muxer = new MediaMuxer(tempFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        trackIndex = -1;
        muxerStarted = false;
        frameIndex = 0;

        argb = new int[width * height];
        yuv = new byte[width * height * 3 / 2];

        running = true;
        thread = new Thread(this::loop, "mp4-encoder");
        thread.start();
    }

    public void push(Bitmap bmp) {
        if (!running) { if (!bmp.isRecycled()) bmp.recycle(); return; }
        Bitmap copy = bmp;
        if (copy.getWidth() != width || copy.getHeight() != height) {
            copy = Bitmap.createScaledBitmap(bmp, width, height, true);
            if (copy != bmp && !bmp.isRecycled()) bmp.recycle();
        }
        if (!queue.offer(copy)) {
            Bitmap old = queue.poll();
            if (old != null && !old.isRecycled()) old.recycle();
            queue.offer(copy);
        }
    }

    private void loop() {
        try {
            while (running || !queue.isEmpty()) {
                Bitmap bmp = queue.poll(200, TimeUnit.MILLISECONDS);
                if (bmp == null) continue;
                feed(bmp);
                if (!bmp.isRecycled()) bmp.recycle();
                drain(false);
            }
            // EOS
            int idx = encoder.dequeueInputBuffer(200_000);
            if (idx >= 0) {
                encoder.queueInputBuffer(idx, 0, 0, pts(), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            }
            drain(true);
        } catch (Exception ignored) {
        } finally {
            releaseCodec();
        }
    }

    private long pts() {
        return frameIndex++ * 1_000_000L / FPS;
    }

    private void feed(Bitmap bmp) {
        int idx;
        try {
            idx = encoder.dequeueInputBuffer(10_000);
        } catch (Exception e) { return; }
        if (idx < 0) return;
        ByteBuffer ib = encoder.getInputBuffer(idx);
        if (ib == null) return;
        ib.clear();
        bmp.getPixels(argb, 0, width, 0, 0, width, height);
        convert(argb, width, height, yuv, colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar);
        ib.put(yuv);
        encoder.queueInputBuffer(idx, 0, yuv.length, pts(), 0);
    }

    private void drain(boolean endOfStream) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int outIdx;
            try {
                outIdx = encoder.dequeueOutputBuffer(info, endOfStream ? 10_000 : 0);
            } catch (Exception e) { return; }
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) return;
                continue;
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!muxerStarted) {
                    trackIndex = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                    muxerStarted = true;
                }
            } else if (outIdx >= 0) {
                ByteBuffer ob = encoder.getOutputBuffer(outIdx);
                if (ob != null && info.size > 0) {
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                        muxer.writeSampleData(trackIndex, ob, info);
                    }
                }
                encoder.releaseOutputBuffer(outIdx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
            }
        }
    }

    private void releaseCodec() {
        try { if (encoder != null) encoder.stop(); } catch (Exception ignored) {}
        try { if (encoder != null) encoder.release(); } catch (Exception ignored) {}
        encoder = null;
        try {
            if (muxer != null) {
                if (muxerStarted) muxer.stop();
                muxer.release();
            }
        } catch (Exception ignored) {}
        muxer = null;
        muxerStarted = false;
    }

    /** 停止并发布到相册，返回展示用路径。 */
    public synchronized String stopAndPublish() {
        running = false;
        try { if (thread != null) thread.join(4000); } catch (InterruptedException ignored) {}
        thread = null;
        Bitmap leftover;
        while ((leftover = queue.poll()) != null) {
            if (!leftover.isRecycled()) leftover.recycle();
        }
        if (tempFile == null || !tempFile.exists() || tempFile.length() < 1024) {
            if (tempFile != null) tempFile.delete();
            return null;
        }
        String name = "AIRLOOK_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
                v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/AirLookClean");
                v.put(MediaStore.Video.Media.IS_PENDING, 1);
                ContentResolver cr = appContext.getContentResolver();
                Uri uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
                if (uri == null) throw new IllegalStateException("insert failed");
                try (InputStream is = new FileInputStream(tempFile);
                     OutputStream os = cr.openOutputStream(uri)) {
                    if (os == null) throw new IllegalStateException("open failed");
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                }
                v.clear();
                v.put(MediaStore.Video.Media.IS_PENDING, 0);
                cr.update(uri, v, null, null);
                tempFile.delete();
                return "Movies/AirLookClean/" + name;
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "AirLookClean");
                if (!dir.exists()) dir.mkdirs();
                File out = new File(dir, name);
                try (InputStream is = new FileInputStream(tempFile);
                     OutputStream os = new FileOutputStream(out)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                }
                tempFile.delete();
                return out.getAbsolutePath();
            }
        } catch (Exception e) {
            return tempFile.getAbsolutePath();
        }
    }

    public boolean isRecording() { return running; }

    /** ARGB -> NV12 / I420 */
    private static void convert(int[] argb, int w, int h, byte[] out, boolean planar) {
        int frames = w * h;
        int yIdx = 0, uIdx = frames, vIdx = frames + frames / 4;
        int uvIdx = frames;
        for (int j = 0; j < h; j++) {
            for (int i = 0; i < w; i++) {
                int c = argb[j * w + i];
                int r = (c >> 16) & 0xff;
                int g = (c >> 8) & 0xff;
                int b = c & 0xff;
                int y = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
                out[yIdx++] = clamp(y);
                if ((j & 1) == 0 && (i & 1) == 0) {
                    int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                    int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                    if (planar) {
                        out[uIdx++] = clamp(u);
                        out[vIdx++] = clamp(v);
                    } else {
                        out[uvIdx++] = clamp(u);
                        out[uvIdx++] = clamp(v);
                    }
                }
            }
        }
    }

    private static byte clamp(int v) {
        return (byte) (v < 0 ? 0 : (v > 255 ? 255 : v));
    }
}