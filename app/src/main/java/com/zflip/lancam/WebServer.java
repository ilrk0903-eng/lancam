package com.zflip.lancam;

import android.content.Context;
import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简内置 HTTP 服务器（端口 8080）：网页控制台 + MJPEG 实时画面 + REST API + 录像/缩略图文件服务。
 */
public class WebServer {
    private static final String TAG = "WebServer";

    /** 由 MainActivity 实现，提供控制与状态。 */
    public interface Controller {
        String statusJson();

        boolean setFlashlight(boolean on);

        boolean setMode(int mode);

        boolean setFocus(boolean auto, float value);

        boolean record(String action);

        boolean start();

        boolean stop();

        boolean screen(String action);

        boolean back();
    }

    private final int port;
    private final Context context;
    private final RecordingStore store;
    private final Controller controller;

    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running;
    private volatile MjpegSource mjpeg;
    private volatile Fmp4Muxer fmp4;
    private byte[] indexHtml;

    public WebServer(int port, Context context, RecordingStore store, Controller controller) {
        this.port = port;
        this.context = context;
        this.store = store;
        this.controller = controller;
    }

    public void setMjpeg(MjpegSource m) {
        this.mjpeg = m;
    }

    public void setFmp4(Fmp4Muxer m) {
        this.fmp4 = m;
    }

    public void start() {
        try {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(port));
            running = true;
            indexHtml = readAsset("index.html");
            acceptThread = new Thread(this::acceptLoop, "web-accept");
            acceptThread.start();
            Log.i(TAG, "web server listening on " + port);
        } catch (Exception e) {
            Log.e(TAG, "web start fail", e);
        }
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = serverSocket.accept();
                new Thread(() -> handle(s), "web-client").start();
            } catch (Exception e) {
                if (running) Log.e(TAG, "accept", e);
            }
        }
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(8000);
            InputStream in = socket.getInputStream();
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());

            String reqLine = readLine(in);
            if (reqLine == null) {
                socket.close();
                return;
            }
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) {
                socket.close();
                return;
            }
            String path = parts[1];

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(line.substring(0, idx).trim().toLowerCase(),
                            line.substring(idx + 1).trim());
                }
            }

            String pathOnly = path;
            int q = path.indexOf('?');
            if (q >= 0) pathOnly = path.substring(0, q);
            Map<String, String> query = parseQuery(path);

            if (pathOnly.equals("/") || pathOnly.equals("/index.html")) {
                serveHtml(out);
            } else if (pathOnly.equals("/stream.mjpg")) {
                serveMjpeg(out);
            } else if (pathOnly.equals("/stream.mp4")) {
                serveFmp4(out);
            } else if (pathOnly.equals("/api/status")) {
                respondJson(out, controller.statusJson());
            } else if (pathOnly.equals("/api/flashlight")) {
                boolean on = "1".equals(query.get("on")) || "true".equalsIgnoreCase(query.get("on"));
                respondJson(out, "{\"ok\":" + controller.setFlashlight(on) + "}");
            } else if (pathOnly.equals("/api/mode")) {
                int m = parseInt(query.get("m"), -1);
                respondJson(out, "{\"ok\":" + controller.setMode(m) + "}");
            } else if (pathOnly.equals("/api/focus")) {
                boolean auto = "1".equals(query.get("auto")) || "true".equalsIgnoreCase(query.get("auto"));
                float v = parseFloat(query.get("v"), 0f);
                respondJson(out, "{\"ok\":" + controller.setFocus(auto, v) + "}");
            } else if (pathOnly.equals("/api/record")) {
                respondJson(out, "{\"ok\":" + controller.record(query.getOrDefault("action", "")) + "}");
            } else if (pathOnly.equals("/api/start")) {
                respondJson(out, "{\"ok\":" + controller.start() + "}");
            } else if (pathOnly.equals("/api/stop")) {
                respondJson(out, "{\"ok\":" + controller.stop() + "}");
            } else if (pathOnly.equals("/api/screen")) {
                respondJson(out, "{\"ok\":" + controller.screen(query.get("action")) + "}");
            } else if (pathOnly.equals("/api/home")) {
                respondJson(out, "{\"ok\":" + controller.back() + "}");
            } else if (pathOnly.equals("/api/recordings")) {
                respondJson(out, listRecordingsJson());
            } else if (pathOnly.equals("/api/delete")) {
                respondJson(out, "{\"ok\":" + deleteRecording(query.get("name")) + "}");
            } else if (pathOnly.startsWith("/video/")) {
                serveFile(out, pathOnly, "video/mp4", headers);
            } else if (pathOnly.startsWith("/thumb/")) {
                serveFile(out, pathOnly, "image/jpeg", headers);
            } else {
                respond(out, 404, "text/plain", "Not Found");
            }
            out.flush();
            socket.close();
        } catch (Exception e) {
            Log.e(TAG, "handle", e);
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    // ---------- 响应 ----------

    private void serveHtml(OutputStream out) throws Exception {
        byte[] b = indexHtml != null ? indexHtml : "<h1>LanCam</h1>".getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(b);
    }

    private void respondJson(OutputStream out, String json) throws Exception {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(b);
    }

    private void respond(OutputStream out, int code, String type, String body) throws Exception {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(b);
    }

    /** fMP4 长连接：MediaSource 通过 fetch 读取，收到 init segment + 连续 moof/mdat。 */
    private void serveFmp4(OutputStream out) throws Exception {
        Fmp4Muxer muxer = fmp4;
        out.write(("HTTP/1.1 200 OK\r\n"
                + "Content-Type: video/mp4\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        if (muxer == null) {
            // 无媒体源时保持连接，避免浏览器频繁重连
            while (running) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    break;
                }
            }
            return;
        }
        final OutputStream target = out;
        final boolean[] alive = {true};
        Fmp4Muxer.SegmentListener listener = muxer.addListener(data -> {
            if (!alive[0]) return;
            try {
                synchronized (target) {
                    target.write(data);
                    target.flush();
                }
            } catch (Exception e) {
                alive[0] = false; // 客户端断开
            }
        });
        try {
            while (running && alive[0]) {
                Thread.sleep(500);
            }
        } catch (InterruptedException e) {
            // ignore
        } finally {
            muxer.removeListener(listener);
        }
    }

    private void serveMjpeg(OutputStream out) throws Exception {
        out.write(("HTTP/1.0 200 OK\r\n"
                + "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        long lastSeq = -1;
        while (running) {
            MjpegSource m = mjpeg;
            if (m != null) {
                byte[] jpeg = m.getLatestJpeg();
                long seq = m.getSeq();
                if (jpeg != null && seq != lastSeq) {
                    StringBuilder sb = new StringBuilder();
                    sb.append("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ")
                            .append(jpeg.length).append("\r\n\r\n");
                    out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                    out.write(jpeg);
                    out.write("\r\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    lastSeq = seq;
                }
            }
            try {
                Thread.sleep(40);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private void serveFile(OutputStream out, String pathOnly, String contentType,
                           Map<String, String> headers) throws Exception {
        String name = pathOnly.substring(pathOnly.lastIndexOf('/') + 1);
        if (name.isEmpty() || name.contains("..") || name.contains("/") || name.contains("\\")) {
            respond(out, 400, "text/plain", "bad request");
            return;
        }
        boolean isThumb = pathOnly.startsWith("/thumb/");
        // 视频走 MediaStore 公共目录；缩略图走私有目录
        File thumbFile = isThumb ? new File(store.getThumbDir(), name) : null;
        long len;
        if (isThumb) {
            if (!thumbFile.exists() || !thumbFile.isFile()) {
                respond(out, 404, "text/plain", "not found");
                return;
            }
            len = thumbFile.length();
        } else {
            len = store.sizeOf(name);
            if (len <= 0 && store.findVideo(name) == null) {
                respond(out, 404, "text/plain", "not found");
                return;
            }
        }
        String range = headers.get("range");
        try (InputStream fis = isThumb ? new FileInputStream(thumbFile) : store.openVideo(name)) {
            if (fis == null) {
                respond(out, 404, "text/plain", "not found");
                return;
            }
            if (range != null && range.startsWith("bytes=")) {
                String spec = range.substring(6);
                long start = 0, end = len - 1;
                int dash = spec.indexOf('-');
                try {
                    if (dash == 0) {
                        long n = Long.parseLong(spec.substring(1));
                        start = Math.max(0, len - n);
                    } else {
                        start = Long.parseLong(spec.substring(0, dash));
                        if (dash < spec.length() - 1) {
                            end = Long.parseLong(spec.substring(dash + 1));
                        }
                    }
                } catch (NumberFormatException e) {
                    start = 0;
                }
                if (end >= len) end = len - 1;
                if (start > end || start < 0) {
                    respond(out, 416, "text/plain", "range not satisfiable");
                    return;
                }
                long count = end - start + 1;
                String head = "HTTP/1.1 206 Partial Content\r\n"
                        + "Content-Type: " + contentType + "\r\n"
                        + "Content-Length: " + count + "\r\n"
                        + "Accept-Ranges: bytes\r\n"
                        + "Content-Range: bytes " + start + "-" + end + "/" + len + "\r\n"
                        + "Cache-Control: no-cache\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(head.getBytes(StandardCharsets.UTF_8));
                skipFully(fis, start);
                byte[] buf = new byte[65536];
                long remaining = count;
                while (remaining > 0) {
                    int r = fis.read(buf, 0, (int) Math.min(buf.length, remaining));
                    if (r < 0) break;
                    out.write(buf, 0, r);
                    remaining -= r;
                }
            } else {
                String head = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: " + contentType + "\r\n"
                        + "Content-Length: " + len + "\r\n"
                        + "Accept-Ranges: bytes\r\n"
                        + "Cache-Control: no-cache\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(head.getBytes(StandardCharsets.UTF_8));
                byte[] buf = new byte[65536];
                int r;
                while ((r = fis.read(buf)) > 0) out.write(buf, 0, r);
            }
        }
    }

    /** InputStream.skip 可能少于请求字节数，循环跳过以保证 Range 精确。 */
    private static void skipFully(InputStream in, long n) throws Exception {
        while (n > 0) {
            long s = in.skip(n);
            if (s <= 0) {
                if (in.read() < 0) break;
                n--;
            } else {
                n -= s;
            }
        }
    }

    // ---------- 录像库 ----------

    private String listRecordingsJson() {
        try {
            List<RecordingStore.Rec> records = store.list();
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (RecordingStore.Rec r : records) {
                if (!first) sb.append(",");
                first = false;
                int dot = r.name.lastIndexOf('.');
                String thumb = (dot > 0 ? r.name.substring(0, dot) : r.name) + ".jpg";
                long dur = r.durationMs > 0 ? r.durationMs : mp4DurationMs(r.name);
                sb.append("{\"name\":\"").append(escape(r.name)).append("\"")
                        .append(",\"size\":").append(r.size)
                        .append(",\"durationMs\":").append(dur)
                        .append(",\"time\":").append(r.time)
                        .append(",\"thumb\":\"").append(escape(thumb)).append("\"}");
            }
            sb.append("]");
            return sb.toString();
        } catch (Exception e) {
            Log.e(TAG, "listRecordings", e);
            return "[]";
        }
    }

    private boolean deleteRecording(String name) {
        return store.delete(name);
    }

    // ---------- 工具 ----------

    private byte[] readAsset(String name) {
        try (InputStream in = context.getAssets().open(name)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Exception e) {
            Log.e(TAG, "readAsset " + name, e);
            return null;
        }
    }

    private String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
        }
        if (c == -1 && b.size() == 0) return null;
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private Map<String, String> parseQuery(String path) {
        Map<String, String> q = new HashMap<>();
        int i = path.indexOf('?');
        if (i < 0) return q;
        String qs = path.substring(i + 1);
        for (String kv : qs.split("&")) {
            int eq = kv.indexOf('=');
            if (eq > 0) {
                try {
                    q.put(URLDecoder.decode(kv.substring(0, eq), "UTF-8"),
                            URLDecoder.decode(kv.substring(eq + 1), "UTF-8"));
                } catch (Exception ignored) {
                }
            } else {
                q.put(kv, "");
            }
        }
        return q;
    }

    private int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return def;
        }
    }

    private float parseFloat(String s, float def) {
        try {
            return Float.parseFloat(s);
        } catch (Exception e) {
            return def;
        }
    }

    private String escape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 兜底读取时长（DURATION 列尚未被系统扫描出时用 MediaMetadataRetriever）。 */
    private long mp4DurationMs(String name) {
        return store.durationOf(name);
    }
}
