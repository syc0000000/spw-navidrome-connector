package com.nbbnbb.spw.navidrome.net;

import com.nbbnbb.spw.navidrome.core.Json;
import com.nbbnbb.spw.navidrome.core.Log;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Subsonic / OpenSubsonic 客户端（令牌认证 + JSON）。
 *
 * <p>认证与请求封装思路参考 Mystery00/spw-navidrome-plugin 的 net/SubsonicClient（MIT）。
 * 只用 {@link HttpURLConnection}：宿主是 jlink 裁剪运行时，没有 {@code java.net.http}。
 */
public final class Subsonic implements AutoCloseable {

    private static final String TAG = "subsonic";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String CLIENT = "spw-navidrome-connector";
    private static final String API_VERSION = "1.16.1";
    private static final int MAX_JSON_BYTES = 16 * 1024 * 1024;
    private static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;

    public static final class ApiException extends IOException {
        public ApiException(String message) {
            super(message);
        }
    }

    private final URI base;
    private final String username;
    private char[] password;
    private final Set<HttpURLConnection> connections = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    public Subsonic(String address, String username, char[] password, boolean allowHttp) {
        this.base = normalize(address, allowHttp);
        if (username == null || username.isBlank() || password == null || password.length == 0) {
            throw new IllegalArgumentException("请输入用户名和密码");
        }
        this.username = username;
        this.password = password.clone();
    }

    /** 规范化服务器根地址：必须是 http(s)，不带账号、查询参数与片段，路径以 / 结尾。 */
    public static URI normalize(String address, boolean allowHttp) {
        try {
            URI u = URI.create(address.trim());
            if (u.getHost() == null
                    || u.getUserInfo() != null
                    || u.getQuery() != null
                    || u.getFragment() != null
                    || !("https".equalsIgnoreCase(u.getScheme())
                            || (allowHttp && "http".equalsIgnoreCase(u.getScheme())))) {
                throw new IllegalArgumentException();
            }
            String path = u.getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            if (!path.endsWith("/")) path += "/";
            int port = u.getPort();
            String scheme = u.getScheme().toLowerCase(Locale.ROOT);
            String host = u.getHost().toLowerCase(Locale.ROOT);
            boolean defaultPort = port == -1
                    || (port == 443 && "https".equals(scheme))
                    || (port == 80 && "http".equals(scheme));
            return URI.create(scheme + "://" + host + (defaultPort ? "" : ":" + port) + path).normalize();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "服务器地址无效：请填 http(s) 根地址（不要追加 /rest），明文 HTTP 需勾选「允许明文 HTTP」");
        }
    }

    public String baseUrl() {
        return base.toASCIIString();
    }

    /** 账号 + 地址的稳定标识（用于区分不同服务器/账号的数据）。 */
    public String identity() {
        return base.toASCIIString() + "\n" + username;
    }

    // ------------------------------------------------------------------ 底层

    private URL endpoint(String method, Map<String, String> params) throws IOException {
        if (closed) throw new ApiException("连接已关闭，请重新连接");
        byte[] bytes = new byte[12];
        RANDOM.nextBytes(bytes);
        String salt = HexFormat.of().formatHex(bytes);
        Map<String, String> q = new LinkedHashMap<>(params);
        q.put("u", username);
        q.put("s", salt);
        q.put("t", token(new String(password), salt));
        q.put("v", API_VERSION);
        q.put("c", CLIENT);
        q.put("f", "json");
        StringJoiner query = new StringJoiner("&");
        q.forEach((k, v) -> query.add(
                URLEncoder.encode(k, StandardCharsets.UTF_8) + "=" + URLEncoder.encode(v, StandardCharsets.UTF_8)));
        try {
            return URI.create(base.toASCIIString() + "rest/" + method + "?" + query).toURL();
        } catch (IllegalArgumentException e) {
            throw new ApiException("请求参数无法编码");
        }
    }

    private static String token(String password, String salt) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            return HexFormat.of().formatHex(md.digest((password + salt).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("MD5 不可用", e);
        }
    }

    public HttpURLConnection open(String method, Map<String, String> params, String range) throws IOException {
        return open(method, params, range, 8000, 30000);
    }

    public HttpURLConnection open(String method, Map<String, String> params, String range, int connectMs, int readMs)
            throws IOException {
        HttpURLConnection c = (HttpURLConnection) endpoint(method, params).openConnection();
        c.setConnectTimeout(connectMs);
        c.setReadTimeout(readMs);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("Accept-Encoding", "identity");
        c.setRequestProperty("User-Agent", CLIENT);
        if (range != null && !range.isBlank()) c.setRequestProperty("Range", range);
        synchronized (this) {
            if (closed) {
                c.disconnect();
                throw new ApiException("连接已关闭");
            }
            connections.add(c);
        }
        return c;
    }

    public void release(HttpURLConnection c) {
        if (c == null) return;
        connections.remove(c);
        c.disconnect();
    }

    /** 调一个返回 JSON 的接口，返回 {@code subsonic-response} 根对象。 */
    public Map<String, Object> request(String method, Map<String, String> params) throws IOException {
        return request(method, params, 8000, 30000);
    }

    public Map<String, Object> request(String method, Map<String, String> params, int connectMs, int readMs)
            throws IOException {
        HttpURLConnection c = open(method, params, null, connectMs, readMs);
        try {
            int status = c.getResponseCode();
            if (status != 200) throw httpError(status);
            byte[] bytes;
            try (InputStream in = c.getInputStream()) {
                bytes = readBounded(in, MAX_JSON_BYTES);
            }
            Map<String, Object> root;
            try {
                root = Json.child(Json.obj(Json.parse(new String(bytes, StandardCharsets.UTF_8))), "subsonic-response");
            } catch (RuntimeException e) {
                throw new ApiException("协议错误：服务器没有返回合法的 Subsonic JSON，请核对地址子路径");
            }
            if ("failed".equals(Json.str(root, "status"))) {
                long code = Json.num(Json.child(root, "error"), "code");
                throw new ApiException(switch ((int) code) {
                    case 40, 41 -> "认证失败：请检查用户名和密码（服务器代码 " + code + "）";
                    case 50 -> "无权访问该资源（服务器代码 50）";
                    case 70 -> "歌曲或资源已不存在（服务器代码 70）";
                    default -> "Subsonic 协议错误（代码 " + code + "），请检查服务器兼容性";
                });
            }
            if (!"ok".equals(Json.str(root, "status"))) {
                throw new ApiException("协议错误：缺少成功状态，请核对服务器地址");
            }
            return root;
        } catch (ApiException e) {
            throw e;
        } catch (IOException e) {
            throw new ApiException("无法连接服务器：" + describe(e));
        } finally {
            release(c);
        }
    }

    /** 取二进制（封面）。 */
    public byte[] bytes(String method, Map<String, String> params, int maxBytes) throws IOException {
        return bytes(method, params, maxBytes, 8000, 30000);
    }

    public byte[] bytes(String method, Map<String, String> params, int maxBytes, int connectMs, int readMs)
            throws IOException {
        HttpURLConnection c = open(method, params, null, connectMs, readMs);
        try {
            int status = c.getResponseCode();
            if (status != 200) throw httpError(status);
            try (InputStream in = c.getInputStream()) {
                return readBounded(in, maxBytes);
            }
        } catch (ApiException e) {
            throw e;
        } catch (IOException e) {
            throw new ApiException("读取失败：" + describe(e));
        } finally {
            release(c);
        }
    }

    @Override
    public void close() {
        closed = true;
        for (HttpURLConnection c : connections) {
            try {
                c.disconnect();
            } catch (Throwable ignored) {
                // 断开失败无妨
            }
        }
        connections.clear();
        char[] pw = password;
        password = new char[0];
        if (pw != null) java.util.Arrays.fill(pw, '\0');
    }

    // ------------------------------------------------------------------ 业务接口

    public void ping() throws IOException {
        request("ping", Map.of());
    }

    /** 专辑列表（getAlbumList2）。 */
    public List<Map<String, Object>> albumList(String type, int size, int offset) throws IOException {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("type", type);
        p.put("size", String.valueOf(size));
        p.put("offset", String.valueOf(offset));
        Map<String, Object> root = request("getAlbumList2", p);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : Json.children(Json.child(root, "albumList2"), "album")) {
            out.add(Json.obj(o));
        }
        return out;
    }

    /** 专辑详情（含 song 列表）。 */
    public Map<String, Object> album(String id) throws IOException {
        Map<String, Object> root = request("getAlbum", Map.of("id", id));
        return Json.child(root, "album");
    }

    public Map<String, Object> song(String id) throws IOException {
        Map<String, Object> root = request("getSong", Map.of("id", id));
        return Json.child(root, "song");
    }

    /** 全部艺术家（展平索引）。 */
    public List<Map<String, Object>> artists() throws IOException {
        Map<String, Object> root = request("getArtists", Map.of());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object index : Json.children(Json.child(root, "artists"), "index")) {
            for (Object artist : Json.children(Json.obj(index), "artist")) {
                out.add(Json.obj(artist));
            }
        }
        return out;
    }

    public List<Map<String, Object>> playlists() throws IOException {
        Map<String, Object> root = request("getPlaylists", Map.of());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : Json.children(Json.child(root, "playlists"), "playlist")) {
            out.add(Json.obj(o));
        }
        return out;
    }

    /** 歌单详情（含 entry 列表）。 */
    public Map<String, Object> playlist(String id) throws IOException {
        Map<String, Object> root = request("getPlaylist", Map.of("id", id));
        return Json.child(root, "playlist");
    }

    public void createPlaylist(String name, List<String> songIds) throws IOException {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("name", name);
        for (int i = 0; i < songIds.size(); i++) p.put("songId", songIds.get(i));
        request("createPlaylist", p);
    }

    /**
     * 更新歌单：{@code songIdToAdd} 追加到末尾，{@code songIndexToRemove} 按当前顺序删除。
     * 两者都不为空时先加后删。
     */
    public void updatePlaylist(String id, String name, List<String> addIds, List<Integer> removeIndexes)
            throws IOException {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("playlistId", id);
        if (name != null && !name.isBlank()) p.put("name", name);
        for (String add : addIds) p.put("songIdToAdd", add);
        for (Integer remove : removeIndexes) p.put("songIndexToRemove", String.valueOf(remove));
        request("updatePlaylist", p);
    }

    public void deletePlaylist(String id) throws IOException {
        request("deletePlaylist", Map.of("id", id));
    }

    /** 上报播放：{@code submission=false} 是「正在播放」，true 是计入播放次数。 */
    public void scrobble(String songId, long timeMs, boolean submission) throws IOException {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("id", songId);
        p.put("time", String.valueOf(timeMs));
        p.put("submission", String.valueOf(submission));
        request("scrobble", p);
    }

    /** OpenSubsonic 结构化歌词（songLyrics 扩展）；服务器不支持时返回 null。 */
    public Map<String, Object> lyricsBySongId(String songId) {
        return lyricsBySongId(songId, 8000, 30000);
    }

    /** 同上，但用更短的超时（宿主歌词钩子在 IO 线程上等结果，不能拖太久）。 */
    public Map<String, Object> lyricsBySongId(String songId, int connectMs, int readMs) {
        try {
            Map<String, Object> root = request("getLyricsBySongId", Map.of("id", songId), connectMs, readMs);
            Map<String, Object> list = Json.child(root, "lyricsList");
            if (list.isEmpty()) return null;
            return list;
        } catch (IOException e) {
            Log.d(TAG, "getLyricsBySongId 不可用：" + e.getMessage());
            return null;
        }
    }

    public byte[] coverArt(String coverArtId, int size) throws IOException {
        return coverArt(coverArtId, size, 8000, 30000);
    }

    public byte[] coverArt(String coverArtId, int size, int connectMs, int readMs) throws IOException {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("id", coverArtId);
        p.put("size", String.valueOf(size));
        return bytes("getCoverArt", p, MAX_IMAGE_BYTES, connectMs, readMs);
    }

    /** 打开原始音频流（format=raw，不转码），可带 Range。 */
    public HttpURLConnection openStream(String songId, String range) throws IOException {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("id", songId);
        p.put("format", "raw");
        return open("stream", p, range);
    }

    // ------------------------------------------------------------------ 工具

    private static byte[] readBounded(InputStream in, int max) throws IOException {
        byte[] buffer = new byte[8192];
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int n;
        int total = 0;
        while ((n = in.read(buffer)) > 0) {
            total += n;
            if (total > max) throw new ApiException("响应过大（超过 " + (max / 1024 / 1024) + " MB）");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private static ApiException httpError(int status) {
        return switch (status) {
            case 401, 403 -> new ApiException("认证失败（HTTP " + status + "）：请检查用户名和密码");
            case 404 -> new ApiException("接口不存在（HTTP 404）：请核对地址是否指向 Navidrome 根路径");
            case 416 -> new ApiException("请求的字节范围无效（HTTP 416）");
            default -> new ApiException("服务器返回 HTTP " + status);
        };
    }

    private static String describe(IOException e) {
        String msg = e.getMessage();
        String head = e.getClass().getSimpleName() + (msg == null ? "" : ": " + msg);
        return head.length() > 200 ? head.substring(0, 200) + "…" : head;
    }
}
