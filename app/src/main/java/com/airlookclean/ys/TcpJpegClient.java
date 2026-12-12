package com.airlookclean.ys;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * 兜底方案：不按 RTSP 解析，直接在 TCP 流里找 JPEG 的 SOI/EOI。
 * 兼容 multipart/x-mixed-replace，以及设备把裸 MJPEG 直接怼在 7060/8032 端口上的情况。
 */
public class TcpJpegClient implements MjpegStream {

    private Socket socket;
    private volatile boolean running;
    private Thread reader;
    private Listener listener;

    private final boolean sendHttpGet;

    public TcpJpegClient(boolean sendHttpGet) {
        this.sendHttpGet = sendHttpGet;
    }

    @Override
    public void start(String host, int port, String path, Listener l) throws Exception {
        this.listener = l;
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 4000);
        socket.setSoTimeout(6000);
        if (sendHttpGet) {
            OutputStream out = socket.getOutputStream();
            String p = (path == null || path.isEmpty()) ? "/live" : path;
            String req = "GET " + p + " HTTP/1.1\r\nHost: " + host + "\r\n" +
                    "User-Agent: AirLookClean\r\nConnection: keep-alive\r\n\r\n";
            out.write(req.getBytes("UTF-8"));
            out.flush();
        }
        running = true;
        reader = new Thread(this::readLoop, "tcp-jpeg");
        reader.start();
    }

    private void readLoop() {
        try {
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
            skipHttpHeaderIfAny(in);
            ByteArrayOutputStream buf = new ByteArrayOutputStream(256 * 1024);
            boolean inFrame = false;
            int prev = -1;
            int b;
            while (running && (b = in.read()) != -1) {
                if (!inFrame) {
                    if (prev == 0xFF && b == 0xD8) {
                        inFrame = true;
                        buf.reset();
                        buf.write(0xFF);
                        buf.write(0xD8);
                    }
                } else {
                    buf.write(b);
                    if (prev == 0xFF && b == 0xD9) {
                        inFrame = false;
                        if (buf.size() > 128 && listener != null) {
                            listener.onJpeg(buf.toByteArray(), 0, 0);
                        }
                        buf.reset();
                    }
                    if (buf.size() > 8 * 1024 * 1024) { // 防御性上限
                        inFrame = false;
                        buf.reset();
                    }
                }
                prev = b;
            }
        } catch (Exception e) {
            if (running && listener != null) listener.onError("TCP: " + e.getMessage());
        } finally {
            stop();
        }
    }

    /** 如果对方回的是 HTTP，就先吃掉响应头，剩下的当 body。 */
    private void skipHttpHeaderIfAny(BufferedInputStream in) throws IOException {
        in.mark(8);
        byte[] magic = new byte[5];
        int got = 0;
        while (got < 5) {
            int r = in.read(magic, got, 5 - got);
            if (r < 0) break;
            got += r;
        }
        boolean http = got == 5 && magic[0] == 'H' && magic[1] == 'T' && magic[2] == 'T' && magic[3] == 'P';
        if (!http) {
            in.reset();
            return;
        }
        // HTTP/1.x 200 OK ... \r\n\r\n
        int p3 = -1, p2 = -1, p1 = -1, x;
        while ((x = in.read()) != -1) {
            if (p3 == '\r' && p2 == '\n' && p1 == '\r' && x == '\n') break;
            p3 = p2; p2 = p1; p1 = x;
        }
    }

    @Override
    public void stop() {
        running = false;
        try { if (socket != null) socket.close(); } catch (IOException ignored) {}
        socket = null;
    }
}