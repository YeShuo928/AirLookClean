package com.airlookclean.ys;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 设备控制通道，协议是从 libmlcamera-2.5.so 的 sendReboot / sendChangeResolution /
 * sendChangePassword 反汇编出来的，和原版逐字节一致：
 *
 *   UDP 发送到 <设备IP>:50000，固定 1024 字节一包：
 *     [0..5]  "SETCMD"
 *     [6..9]  seq，小端
 *     [10]    cmd
 *     [11]    0
 *     [12..13] payload 长度，小端
 *     [14..]  payload
 *   回包：[0..5] = "RETCMD"，[10] = cmd，[12..13] = 长度（小端），[14..] = payload
 *
 * cmd：2=改密码（ASCII），4=重启（无 payload），8=改分辨率（w u16 LE + h u16 LE + fmt u8，MJPEG=1）
 *
 * 注意：之前用 TCP 8032 是错的，原厂控制通道是 UDP 50000。
 */
public class DeviceControl {

    public static final int PORT = 50000;

    private static final byte[] MAGIC_REQ = "SETCMD".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] MAGIC_RES = "RETCMD".getBytes(StandardCharsets.US_ASCII);
    private static final int PACKET = 1024;

    private final String host;
    private final int port;
    private DatagramSocket socket;
    private int seq = (int) (System.currentTimeMillis() & 0x7fffffff);

    public DeviceControl(String host) {
        this(host, PORT);
    }

    public DeviceControl(String host, int port) {
        this.host = host;
        this.port = port;
    }

    public synchronized void close() {
        if (socket != null) {
            socket.close();
            socket = null;
        }
    }

    private void ensureSocket() throws IOException {
        if (socket == null || socket.isClosed()) {
            socket = new DatagramSocket();
            socket.setSoTimeout(1200);
        }
    }

    /** 发一条命令并等回包；返回 payload（可能为空）。 */
    public synchronized byte[] exec(int cmd, byte[] payload) throws IOException {
        if (payload == null) payload = new byte[0];
        if (payload.length > PACKET - 14) throw new IOException("payload 太长");

        ensureSocket();
        SocketAddress addr = new InetSocketAddress(InetAddress.getByName(host), port);

        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            byte[] buf = new byte[PACKET];
            System.arraycopy(MAGIC_REQ, 0, buf, 0, 6);
            int s = ++seq;
            buf[6] = (byte) s;
            buf[7] = (byte) (s >> 8);
            buf[8] = (byte) (s >> 16);
            buf[9] = (byte) (s >> 24);
            buf[10] = (byte) cmd;
            buf[11] = 0;
            buf[12] = (byte) payload.length;
            buf[13] = 0;
            System.arraycopy(payload, 0, buf, 14, payload.length);
            socket.send(new DatagramPacket(buf, PACKET, addr));

            byte[] rbuf = new byte[PACKET];
            DatagramPacket res = new DatagramPacket(rbuf, rbuf.length);
            try {
                socket.receive(res);
            } catch (IOException e) {
                last = e;
                continue;
            }
            if (res.getLength() < 14) { last = new IOException("回包太短 " + res.getLength()); continue; }
            if (!Arrays.equals(Arrays.copyOfRange(rbuf, 0, 6), MAGIC_RES)) {
                last = new IOException("回包 magic 不对");
                continue;
            }
            int rcmd = rbuf[10] & 0xff;
            int len = (rbuf[12] & 0xff) | ((rbuf[13] & 0xff) << 8);
            if (rcmd != (cmd & 0xff) || len > PACKET - 14) {
                last = new IOException("回包 cmd=" + rcmd + " len=" + len);
                continue;
            }
            return len == 0 ? new byte[0] : Arrays.copyOfRange(rbuf, 14, 14 + len);
        }
        throw last == null ? new IOException("无回包") : last;
    }

    public void reboot() throws IOException {
        exec(4, null);
    }

    public void setResolution(int width, int height, int fmt) throws IOException {
        byte[] p = new byte[]{
                (byte) (width & 0xff), (byte) ((width >> 8) & 0xff),
                (byte) (height & 0xff), (byte) ((height >> 8) & 0xff),
                (byte) (fmt & 0xff)
        };
        exec(8, p);
    }

    public void setPassword(String pwd) throws IOException {
        exec(2, pwd.getBytes(StandardCharsets.US_ASCII));
    }
}
