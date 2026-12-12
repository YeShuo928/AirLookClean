package com.airlookclean.ys;

/** 抽象出两种传输方式：RTSP/RTP 和 裸 TCP MJPEG。 */
public interface MjpegStream {

    interface Listener {
        void onJpeg(byte[] jpeg, int width, int height);
        void onError(String message);
    }

    void start(String host, int port, String path, Listener listener) throws Exception;
    void stop();
}