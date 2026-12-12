package com.airlookclean.ys;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 最小可用的 RTSP + RTP/JPEG(单包 & RFC2435 分片) 客户端。
 * 原厂用的是 ffmpeg；这里只保留 MJPEG 需要的部分，避免拖进一堆 .so。
 */
public class RtspMjpegClient implements MjpegStream {

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private volatile boolean running;
    private Thread reader;
    private Listener listener;
    private int cseq = 1;
    private String session;
    private String baseUrl;
    private final ByteArrayOutputStream frame = new ByteArrayOutputStream(256 * 1024);
    private int frameW, frameH;

    @Override
    public void start(String host, int port, String path, Listener l) throws Exception {
        this.listener = l;
        this.baseUrl = "rtsp://" + host + ":" + port + (path == null || path.isEmpty() ? "/live" : path);
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 5000);
        socket.setSoTimeout(8000);
        in = socket.getInputStream();
        out = socket.getOutputStream();

        Map<String, String> opt = request("OPTIONS", baseUrl, null);
        if (!opt.getOrDefault("_status", "").contains("200")) {
            throw new IOException("OPTIONS failed: " + opt.get("_status"));
        }

        Map<String, String> desc = request("DESCRIBE", baseUrl,
                "Accept: application/sdp\r\n");
        String sdp = desc.get("_body");
        if (sdp == null || sdp.isEmpty()) throw new IOException("empty SDP");

        String control = null;
        int payload = -1;
        boolean inVideo = false;
        for (String raw : sdp.split("\r?\n")) {
            String line = raw.trim();
            if (line.startsWith("m=")) {
                inVideo = line.startsWith("m=video");
                if (inVideo) payload = -1;
                continue;
            }
            if (!inVideo) continue;
            if (line.startsWith("a=control:")) control = line.substring("a=control:".length()).trim();
            if (line.startsWith("a=rtpmap:")) {
                // a=rtpmap:26 JPEG/90000
                String[] p = line.substring("a=rtpmap:".length()).split("\\s+");
                if (p.length >= 2 && p[1].toUpperCase(Locale.US).startsWith("JPEG")) {
                    try { payload = Integer.parseInt(p[0]); } catch (NumberFormatException ignored) {}
                }
            }
        }

        String setupUrl = baseUrl;
        if (control != null && !control.isEmpty() && !"*".equals(control)) {
            setupUrl = control.startsWith("rtsp://") ? control : baseUrl + "/" + control;
        }

        Map<String, String> setup = request("SETUP", setupUrl,
                "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n");
        if (!setup.getOrDefault("_status", "").contains("200")) {
            throw new IOException("SETUP failed: " + setup.get("_status"));
        }
        session = setup.get("session");
        if (session != null) {
            int semi = session.indexOf(';');
            if (semi > 0) session = session.substring(0, semi);
        }

        Map<String, String> play = request("PLAY", baseUrl, "Range: npt=0.000-\r\n");
        if (!play.getOrDefault("_status", "").contains("200")) {
            throw new IOException("PLAY failed: " + play.get("_status"));
        }

        socket.setSoTimeout(0);
        running = true;
        reader = new Thread(this::readLoop, "rtsp-reader");
        reader.start();
    }

    private Map<String, String> request(String method, String uri, String extra) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(uri).append(" RTSP/1.0\r\n");
        sb.append("CSeq: ").append(cseq++).append("\r\n");
        sb.append("User-Agent: AirLookClean\r\n");
        if (session != null) sb.append("Session: ").append(session).append("\r\n");
        if (extra != null) sb.append(extra);
        sb.append("\r\n");
        out.write(sb.toString().getBytes("UTF-8"));
        out.flush();
        return readResponse();
    }

    private Map<String, String> readResponse() throws IOException {
        Map<String, String> res = new HashMap<>();
        String status = readLine();
        if (status == null) throw new IOException("connection closed");
        res.put("_status", status);
        int contentLength = 0;
        while (true) {
            String line = readLine();
            if (line == null || line.isEmpty()) break;
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                String v = line.substring(colon + 1).trim();
                res.put(k, v);
                if (k.equals("content-length")) {
                    try { contentLength = Integer.parseInt(v); } catch (NumberFormatException ignored) {}
                }
            }
        }
        if (contentLength > 0) {
            byte[] body = readFully(contentLength);
            res.put("_body", new String(body, "UTF-8"));
        }
        return res;
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(128);
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) break;
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString("UTF-8");
    }

    private byte[] readFully(int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new IOException("eof");
            off += r;
        }
        return buf;
    }

    private void readLoop() {
        try {
            while (running) {
                int b = in.read();
                if (b < 0) break;
                if (b != '$') continue;                 // 跳过 keep-alive 等杂字节
                int channel = in.read();
                int len = (in.read() << 8) | in.read();
                if (len <= 0 || len > 2 * 1024 * 1024) continue;
                byte[] pkt = readFully(len);
                if (channel == 0) handleRtp(pkt);
            }
        } catch (Exception e) {
            if (running && listener != null) listener.onError("RTSP: " + e.getMessage());
        } finally {
            stop();
        }
    }

    private void handleRtp(byte[] pkt) {
        if (pkt.length < 12) return;
        int cc = pkt[0] & 0x0f;
        boolean marker = (pkt[1] & 0x80) != 0;
        int off = 12 + cc * 4;
        if ((pkt[0] & 0x10) != 0 && off + 4 <= pkt.length) {
            int extWords = ((pkt[off + 2] & 0xff) << 8) | (pkt[off + 3] & 0xff);
            off += 4 + extWords * 4;
        }
        if (off + 8 > pkt.length) return;

        int fragOffset = ((pkt[off + 1] & 0xff) << 16) | ((pkt[off + 2] & 0xff) << 8) | (pkt[off + 3] & 0xff);
        int w = (pkt[off + 6] & 0xff) * 8;
        int h = (pkt[off + 7] & 0xff) * 8;
        int dataOff = off + 8;

        if (fragOffset == 0) {
            if (frame.size() > 0) emit();
            frameW = w;
            frameH = h;
        }
        frame.write(pkt, dataOff, pkt.length - dataOff);
        if (marker) emit();
    }

    private void emit() {
        if (frame.size() < 128) { frame.reset(); return; }
        byte[] jpeg = frame.toByteArray();
        frame.reset();
        if (listener != null) listener.onJpeg(jpeg, frameW, frameH);
    }

    @Override
    public void stop() {
        running = false;
        try { if (socket != null) socket.close(); } catch (IOException ignored) {}
        socket = null;
        in = null;
        out = null;
    }
}