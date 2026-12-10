package com.zflip.lancam;

import android.util.Base64;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * 极简 RTSP 服务器：把 MediaCodec 输出的 H.264 流通过 RTP/UDP 推送给一个观看端。
 * 观看端（如 VLC）用 rtsp://<ip>:8554/cam 播放。
 */
public class RtspServer {
    private static final String TAG = "RtspServer";

    private final int port;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running;

    private volatile byte[] sps;
    private volatile byte[] pps;
    private volatile ClientSession session;

    public RtspServer(int port) {
        this.port = port;
    }

    public synchronized void updateSps(byte[] s) {
        this.sps = s;
    }

    public synchronized void updatePps(byte[] p) {
        this.pps = p;
    }

    private synchronized byte[] getSps() {
        return sps;
    }

    private synchronized byte[] getPps() {
        return pps;
    }

    public void start() throws Exception {
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(port));
        running = true;
        acceptThread = new Thread(this::acceptLoop, "rtsp-accept");
        acceptThread.start();
        Log.i(TAG, "RTSP server listening on " + port);
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {
        }
        ClientSession cs = session;
        if (cs != null) cs.close();
        session = null;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = serverSocket.accept();
                new Thread(() -> handle(s), "rtsp-client").start();
            } catch (Exception e) {
                if (running) Log.e(TAG, "accept error", e);
            }
        }
    }

    /** 由编码线程调用：把一个视频帧的若干 NAL 单元推给当前观看端。 */
    public void onFrame(List<byte[]> nals, long ptsUs) {
        ClientSession cs = session;
        if (cs != null && cs.playing) {
            cs.send(nals, ptsUs);
        }
    }

    private void handle(Socket socket) {
        ClientSession cs = null;
        try {
            socket.setSoTimeout(60000);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
            OutputStream out = socket.getOutputStream();
            cs = new ClientSession(socket.getInetAddress());

            while (running) {
                String req;
                try {
                    req = in.readLine();
                } catch (SocketTimeoutException te) {
                    // 客户端长时间无请求（保活间隔内的空闲）：不视为断开，继续等待
                    continue;
                }
                if (req == null) break;
                req = req.trim();
                if (req.isEmpty()) continue;
                Log.d(TAG, "RTSP <- " + req);
                String[] parts = req.split(" ");
                if (parts.length < 2) break;
                String method = parts[0];
                String url = parts[1];

                Map<String, String> headers = new HashMap<>();
                String line;
                int contentLength = 0;
                while ((line = in.readLine()) != null && !line.isEmpty()) {
                    int idx = line.indexOf(':');
                    if (idx > 0) {
                        headers.put(line.substring(0, idx).trim().toLowerCase(),
                                line.substring(idx + 1).trim());
                    }
                }
                String cl = headers.get("content-length");
                if (cl != null) {
                    try {
                        contentLength = Integer.parseInt(cl);
                    } catch (Exception ignored) {
                    }
                }
                if (contentLength > 0) {
                    char[] body = new char[contentLength];
                    int read = 0;
                    while (read < contentLength) {
                        int r = in.read(body, read, contentLength - read);
                        if (r < 0) break;
                        read += r;
                    }
                }

                String cseq = headers.getOrDefault("cseq", "1");

                switch (method) {
                    case "OPTIONS":
                        respond(out, cseq, "200 OK",
                                "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER\r\n", "");
                        break;

                    case "GET_PARAMETER":
                    case "SET_PARAMETER":
                        // VLC 等客户端用 GET_PARAMETER 做会话保活，必须回 200 而非 405
                        respond(out, cseq, "200 OK",
                                "Session: " + cs.sessionId + "\r\n", "");
                        break;

                    case "DESCRIBE": {
                        byte[] s = getSps();
                        byte[] p = getPps();
                        if (s == null || p == null) {
                            respond(out, cseq, "503 Service Unavailable", "", "");
                        } else {
                            String sdp = makeSdp(s, p);
                            respond(out, cseq, "200 OK",
                                    "Content-Type: application/sdp\r\nContent-Length: "
                                            + sdp.length() + "\r\n", sdp);
                        }
                        break;
                    }

                    case "SETUP": {
                        String transport = headers.getOrDefault("transport", "");
                        int clientPort = parseClientPort(transport);
                        if (clientPort <= 0) {
                            respond(out, cseq, "461 Unsupported Transport", "", "");
                            break;
                        }
                        cs.rtpPort = clientPort;
                        cs.openRtpSocket();
                        session = cs;
                        String resp = "Transport: RTP/AVP;unicast;client_port=" + clientPort
                                + "-" + (clientPort + 1)
                                + ";server_port=9000-9001;ssrc=" + cs.ssrc + ";mode=play\r\n"
                                + "Session: " + cs.sessionId + "\r\n";
                        respond(out, cseq, "200 OK", resp, "");
                        break;
                    }

                    case "PLAY":
                        cs.playing = true;
                        cs.waitKeyframe = true;
                        cs.sessionHeader = headers.getOrDefault("session", cs.sessionId);
                        respond(out, cseq, "200 OK",
                                "Session: " + cs.sessionId + "\r\n"
                                        + "RTP-Info: url=" + url + "\r\n", "");
                        break;

                    case "TEARDOWN":
                        cs.playing = false;
                        if (session == cs) session = null;
                        respond(out, cseq, "200 OK", "", "");
                        return;

                    default:
                        respond(out, cseq, "405 Method Not Allowed", "", "");
                        break;
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "client handler error", e);
        } finally {
            if (cs != null) {
                cs.playing = false;
                if (session == cs) session = null;
            }
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private int parseClientPort(String transport) {
        int i = transport.indexOf("client_port=");
        if (i < 0) return 0;
        String s = transport.substring(i + "client_port=".length());
        int dash = s.indexOf('-');
        if (dash > 0) s = s.substring(0, dash);
        s = s.replaceAll("[^0-9]", "");
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return 0;
        }
    }

    private void respond(OutputStream out, String cseq, String status, String extra, String body)
            throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("RTSP/1.0 ").append(status).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        sb.append(extra);
        sb.append("\r\n");
        if (body != null && !body.isEmpty()) sb.append(body);
        out.write(sb.toString().getBytes("UTF-8"));
        out.flush();
    }

    private String makeSdp(byte[] sps, byte[] pps) {
        String profileLevelId = String.format("%02X%02X%02X",
                sps[1] & 0xFF, sps[2] & 0xFF, sps[3] & 0xFF);
        String sprop = Base64.encodeToString(sps, Base64.NO_WRAP) + ","
                + Base64.encodeToString(pps, Base64.NO_WRAP);
        return "v=0\r\n"
                + "o=- 0 0 IN IP4 0.0.0.0\r\n"
                + "s=LanCam\r\n"
                + "c=IN IP4 0.0.0.0\r\n"
                + "t=0 0\r\n"
                + "a=tool:LanCam\r\n"
                + "m=video 0 RTP/AVP 96\r\n"
                + "a=rtpmap:96 H264/90000\r\n"
                + "a=fmtp:96 packetization-mode=1; profile-level-id=" + profileLevelId
                + "; sprop-parameter-sets=" + sprop + "\r\n"
                + "a=control:track1\r\n";
    }

    /** 把一个 H.264 字节块按起始码拆成若干 NAL（去掉起始码，保留 NAL 头）。 */
    public static List<byte[]> splitNals(byte[] data) {
        List<byte[]> nals = new ArrayList<>();
        int n = data.length;
        int i = 0;
        while (i < n) {
            int startLen = 0;
            if (i + 2 < n && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                startLen = 3;
            } else if (i + 3 < n && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0
                    && data[i + 3] == 1) {
                startLen = 4;
            }
            if (startLen == 0) {
                i++;
                continue;
            }
            int nalStart = i + startLen;
            int j = nalStart;
            while (j < n) {
                boolean found = (j + 2 < n && data[j] == 0 && data[j + 1] == 0 && data[j + 2] == 1)
                        || (j + 3 < n && data[j] == 0 && data[j + 1] == 0 && data[j + 2] == 0
                        && data[j + 3] == 1);
                if (found) break;
                j++;
            }
            byte[] nal = new byte[j - nalStart];
            System.arraycopy(data, nalStart, nal, 0, nal.length);
            nals.add(nal);
            i = j;
        }
        return nals;
    }

    private class ClientSession {
        final InetAddress clientAddr;
        final String sessionId;
        final long ssrc;
        int rtpPort;
        DatagramSocket rtpSocket;
        volatile boolean playing;
        volatile boolean waitKeyframe = true;
        String sessionHeader;
        int seq = new Random().nextInt() & 0xffff;
        long tsBase = new Random().nextInt() & 0xffffffffL;
        long firstNs = -1;

        ClientSession(InetAddress addr) {
            this.clientAddr = addr;
            this.sessionId = Long.toHexString(new Random().nextLong());
            this.ssrc = new Random().nextInt() & 0xffffffffL;
        }

        void openRtpSocket() throws Exception {
            if (rtpSocket == null || rtpSocket.isClosed()) {
                rtpSocket = new DatagramSocket();
            }
        }

        void close() {
            playing = false;
            try {
                if (rtpSocket != null) rtpSocket.close();
            } catch (Exception ignored) {
            }
        }

        synchronized void send(List<byte[]> nals, long ptsUs) {
            if (!playing || rtpSocket == null || rtpSocket.isClosed()) return;
            try {
                boolean key = false;
                for (byte[] nal : nals) {
                    if ((nal[0] & 0x1F) == 5) {
                        key = true;
                        break;
                    }
                }
                // 刚 PLAY 后，等到第一个关键帧（IDR）再开始发送，避免解码端从半帧起步花屏
                if (waitKeyframe && !key) return;
                waitKeyframe = false;

                long ts;
                long nowNs = System.nanoTime();
                if (firstNs < 0) {
                    firstNs = nowNs;
                    ts = tsBase;
                } else {
                    ts = tsBase + (nowNs - firstNs) * 90L / 1_000_000L;
                }

                List<byte[]> out = new ArrayList<>();
                if (key) {
                    byte[] s = getSps();
                    byte[] p = getPps();
                    if (s != null) out.add(s);
                    if (p != null) out.add(p);
                }
                out.addAll(nals);

                for (int i = 0; i < out.size(); i++) {
                    boolean marker = (i == out.size() - 1);
                    sendNal(out.get(i), ts, marker);
                }
            } catch (Exception e) {
                Log.e(TAG, "send error", e);
            }
        }

        private void sendNal(byte[] nal, long ts, boolean marker) throws Exception {
            int maxPayload = 1188; // RTP payload 上限，避免超过 MTU
            if (nal.length <= maxPayload) {
                sendRtp(nal, ts, marker);
            } else {
                // FU-A 分片
                byte fuIndicator = (byte) ((nal[0] & 0xE0) | 28);
                int type = nal[0] & 0x1F;
                int offset = 1;
                while (offset < nal.length) {
                    int len = Math.min(maxPayload - 2, nal.length - offset);
                    boolean first = (offset == 1);
                    boolean last = (offset + len >= nal.length);
                    byte fuHeader = (byte) ((first ? 0x80 : 0) | (last ? 0x40 : 0) | type);
                    byte[] pkt = new byte[len + 2];
                    pkt[0] = fuIndicator;
                    pkt[1] = fuHeader;
                    System.arraycopy(nal, offset, pkt, 2, len);
                    sendRtp(pkt, ts, marker && last);
                    offset += len;
                }
            }
        }

        private void sendRtp(byte[] payload, long ts, boolean marker) throws Exception {
            byte[] pkt = new byte[12 + payload.length];
            pkt[0] = (byte) 0x80;
            pkt[1] = (byte) (96 | (marker ? 0x80 : 0));
            pkt[2] = (byte) ((seq >> 8) & 0xff);
            pkt[3] = (byte) (seq & 0xff);
            pkt[4] = (byte) ((ts >> 24) & 0xff);
            pkt[5] = (byte) ((ts >> 16) & 0xff);
            pkt[6] = (byte) ((ts >> 8) & 0xff);
            pkt[7] = (byte) (ts & 0xff);
            pkt[8] = (byte) ((ssrc >> 24) & 0xff);
            pkt[9] = (byte) ((ssrc >> 16) & 0xff);
            pkt[10] = (byte) ((ssrc >> 8) & 0xff);
            pkt[11] = (byte) (ssrc & 0xff);
            System.arraycopy(payload, 0, pkt, 12, payload.length);
            seq = (seq + 1) & 0xffff;
            DatagramPacket dp = new DatagramPacket(pkt, pkt.length, clientAddr, rtpPort);
            rtpSocket.send(dp);
        }
    }
}
