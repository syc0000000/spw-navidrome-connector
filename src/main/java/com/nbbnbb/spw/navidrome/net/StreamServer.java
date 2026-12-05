package com.nbbnbb.spw.navidrome.net;

import com.nbbnbb.spw.navidrome.core.Log;
import com.nbbnbb.spw.navidrome.core.Perf;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 本地回环音频流服务：把 Navidrome 的原始音频以稳定的 {@code http://127.0.0.1:端口/nd/<songId>} 暴露给宿主。
 *
 * <p>宿主播放曲目时用它自带的 {@code HttpRangeBassStream} 拉流（HTTP Range + 预取 + 断线重连），
 * 所以 {@code Track.path} 必须是长期有效的地址；这里只监听 127.0.0.1、只服务已登记的歌曲 id，
 * 不接受任意上游地址。
 *
 * <p>宿主是 jlink 裁剪运行时（没有 {@code jdk.httpserver}），因此用裸 {@link ServerSocket} 手写 HTTP/1.1。
 */
public final class StreamServer {

    private static final String TAG = "stream";
    public static final int PREFERRED_PORT = 45330;
    private static final int BUFFER = 64 * 1024;
    private static final int MAX_HEADER_LINE = 8192;

    private static volatile StreamServer instance;

    private final Set<String> allowed = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> requested = new ConcurrentHashMap<>();
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final AtomicLong served = new AtomicLong();

    private volatile Subsonic client;
    private volatile CoverProvider coverProvider;
    private volatile ServerSocket server;
    private volatile ExecutorService pool;
    private volatile int port = -1;
    private volatile String lastSongId;
    private volatile boolean stopped;

    private StreamServer() {}

    /** 启动（幂等）。返回实际监听端口；失败返回 -1。 */
    public static synchronized int start(Subsonic client) {
        StreamServer existing = instance;
        if (existing != null && existing.server != null) {
            existing.client = client;
            return existing.port;
        }
        StreamServer created = new StreamServer();
        created.client = client;
        for (int candidate : new int[] {PREFERRED_PORT, 0}) {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), candidate), 32);
                ExecutorService p = Executors.newFixedThreadPool(4, r -> {
                    Thread t = new Thread(r, "spw-nd-stream");
                    t.setDaemon(true);
                    return t;
                });
                created.server = ss;
                created.pool = p;
                created.port = ss.getLocalPort();
                instance = created;
                ServerSocket bound = ss;
                Thread acceptor = new Thread(() -> created.acceptLoop(bound), "spw-nd-stream-accept");
                acceptor.setDaemon(true);
                acceptor.start();
                Log.i(TAG, "本地流服务已启动：" + created.baseUrl() + "（首选端口 " + PREFERRED_PORT
                        + (created.port == PREFERRED_PORT ? " 命中" : " 被占，已退化为随机端口") + "）");
                return created.port;
            } catch (Throwable t) {
                Log.w(TAG, "端口 " + candidate + " 启动失败：" + t);
                closeQuietly(ss);
            }
        }
        Log.w(TAG, "本地流服务启动失败：宿主仍可播放，但写库的曲目 path 将不可用");
        return -1;
    }

    public static synchronized void stop() {
        StreamServer self = instance;
        instance = null;
        if (self == null) return;
        self.stopped = true;
        ServerSocket ss = self.server;
        self.server = null;
        self.port = -1;
        closeQuietly(ss);
        for (Socket c : self.clients) closeQuietly(c);
        self.clients.clear();
        ExecutorService p = self.pool;
        self.pool = null;
        if (p != null) p.shutdownNow();
        self.client = null;
        Log.i(TAG, "本地流服务已停止（累计响应 " + self.served.get() + " 次）");
    }

    public static StreamServer get() {
        return instance;
    }

    public int port() {
        return port;
    }

    public String baseUrl() {
        int p = port;
        return p <= 0 ? null : "http://127.0.0.1:" + p;
    }

    public String url(String songId) {
        String base = baseUrl();
        return base == null ? null : base + "/nd/" + songId;
    }

    public boolean owns(String url) {
        String base = baseUrl();
        return base != null && url != null && url.startsWith(base + "/nd/");
    }

    public void allow(String songId) {
        if (songId != null && !songId.isBlank()) allowed.add(songId);
    }

    public void allowAll(Collection<String> ids) {
        if (ids == null) return;
        for (String id : ids) allow(id);
    }

    public void clearAllowed() {
        allowed.clear();
    }

    /** 最近一次被宿主请求取流的歌曲 id（没有 LIBRARY_READ 权限时用它判断「当前在播」）。 */
    public String lastSongId() {
        return lastSongId;
    }

    public long lastRequestAt(String songId) {
        Long v = requested.get(songId);
        return v == null ? 0L : v;
    }

    public void setClient(Subsonic client) {
        this.client = client;
    }

    /** 封面端点：songId → 图片字节（null 表示没有）。 */
    public interface CoverProvider {
        byte[] cover(String songId);
    }

    public void setCoverProvider(CoverProvider provider) {
        this.coverProvider = provider;
    }

    // ------------------------------------------------------------------ 服务循环

    private void acceptLoop(ServerSocket bound) {
        while (!stopped && bound != null && !bound.isClosed()) {
            try {
                Socket socket = bound.accept();
                clients.add(socket);
                ExecutorService p = pool;
                if (p == null) {
                    closeQuietly(socket);
                    continue;
                }
                long acceptedAt = System.nanoTime();
                p.submit(() -> {
                    try {
                        handle(socket, System.nanoTime() - acceptedAt);
                    } catch (Throwable t) {
                        Log.d(TAG, "连接处理异常：" + t);
                    } finally {
                        clients.remove(socket);
                        closeQuietly(socket);
                    }
                });
            } catch (Throwable t) {
                if (!stopped) Log.d(TAG, "accept 失败：" + t);
            }
        }
    }

    private void handle(Socket socket, long waitedNanos) throws IOException {
        socket.setSoTimeout(20000);
        InputStream in = socket.getInputStream();
        String requestLine = readLine(in);
        if (requestLine == null || requestLine.isBlank()) return;
        String[] parts = requestLine.split(" ");
        String method = parts[0];
        String target = parts.length > 1 ? parts[1] : "/";
        String range = null;
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            if (line.substring(0, colon).trim().equalsIgnoreCase("Range")) {
                range = line.substring(colon + 1).trim();
            }
        }

        String path = target;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        if (path.startsWith("/cover/")) {
            serveCover(socket, method, path.substring("/cover/".length()), waitedNanos);
            return;
        }
        if (!path.startsWith("/nd/")) {
            respondText(socket, 404, "not found");
            return;
        }
        String songId = path.substring(4);
        if (!allowed.contains(songId)) {
            respondText(socket, 404, "unknown song");
            return;
        }
        Subsonic active = client;
        if (active == null) {
            respondText(socket, 503, "not connected");
            return;
        }

        requested.put(songId, System.currentTimeMillis());
        lastSongId = songId;
        served.incrementAndGet();
        Perf.record("http-queue", "取流 " + songId, waitedNanos);

        HttpURLConnection up = null;
        try {
            up = active.openStream(songId, range);
            int status = up.getResponseCode();
            if (status != 200 && status != 206) {
                respondText(socket, status == 416 ? 416 : 502, "upstream " + status);
                return;
            }
            String contentType = up.getContentType() != null ? up.getContentType() : "audio/mpeg";
            String contentLength = up.getHeaderField("Content-Length");
            String contentRange = up.getHeaderField("Content-Range");
            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 ").append(status).append(status == 206 ? " Partial Content" : " OK").append("\r\n");
            head.append("Content-Type: ").append(contentType).append("\r\n");
            head.append("Accept-Ranges: bytes\r\n");
            if (contentLength != null) head.append("Content-Length: ").append(contentLength).append("\r\n");
            if (contentRange != null) head.append("Content-Range: ").append(contentRange).append("\r\n");
            head.append("Connection: close\r\n\r\n");
            OutputStream out = socket.getOutputStream();
            out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (!"HEAD".equalsIgnoreCase(method)) {
                try (InputStream body = up.getInputStream()) {
                    byte[] buf = new byte[BUFFER];
                    int n;
                    while ((n = body.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                }
            }
            out.flush();
        } catch (IOException e) {
            Log.d(TAG, "取流失败（" + songId + "）：" + e);
            try {
                respondText(socket, 502, "upstream error");
            } catch (IOException ignored) {
                // 客户端已断开
            }
        } finally {
            active.release(up);
        }
    }

    private static void respondText(Socket socket, int status, String message) throws IOException {
        byte[] body = message.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " " + reason(status) + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    /** 封面端点：宿主播放页会自己 HTTP GET 这个地址（见 HostCastRegistry）。 */
    private void serveCover(Socket socket, String method, String songId, long waitedNanos) throws IOException {
        long t0 = System.nanoTime();
        String waited = "排队 " + (waitedNanos / 1000L) + "µs";
        if (songId.isEmpty() || songId.contains("/") || !allowed.contains(songId)) {
            respondText(socket, 404, "unknown song");
            return;
        }
        CoverProvider provider = coverProvider;
        byte[] bytes = provider == null ? null : provider.cover(songId);
        if (bytes == null || bytes.length == 0) {
            respondText(socket, 404, "no cover");
            Perf.record("cover-http", songId + " 无封面 " + waited, System.nanoTime() - t0);
            return;
        }
        String mime = com.nbbnbb.spw.navidrome.svc.Covers.sniffMime(bytes);
        if (mime == null) {
            respondText(socket, 415, "unsupported image");
            return;
        }
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Cache-Control: max-age=86400\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        if (!"HEAD".equalsIgnoreCase(method)) out.write(bytes);
        out.flush();
        served.incrementAndGet();
        Perf.record("cover-http", songId + " " + bytes.length + "B " + waited, System.nanoTime() - t0);
    }

    private static String reason(int status) {
        return switch (status) {
            case 200 -> "OK";
            case 206 -> "Partial Content";
            case 404 -> "Not Found";
            case 416 -> "Range Not Satisfiable";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            default -> "Error";
        };
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                int len = b.length();
                if (len > 0 && b.charAt(len - 1) == '\r') b.setLength(len - 1);
                return b.toString();
            }
            b.append((char) c);
            if (b.length() > MAX_HEADER_LINE) throw new IOException("header too long");
        }
        return b.length() == 0 ? null : b.toString();
    }

    private static void closeQuietly(ServerSocket ss) {
        if (ss == null) return;
        try {
            ss.close();
        } catch (Throwable ignored) {
            // 忽略
        }
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (Throwable ignored) {
            // 忽略
        }
    }
}
