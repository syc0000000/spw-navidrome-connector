package com.nbbnbb.spw.navidrome.svc;

import com.nbbnbb.spw.navidrome.core.HostWorker;
import com.nbbnbb.spw.navidrome.core.Json;
import com.nbbnbb.spw.navidrome.core.Perf;
import com.nbbnbb.spw.navidrome.core.Log;
import com.nbbnbb.spw.navidrome.host.HostCastRegistry;
import com.nbbnbb.spw.navidrome.host.HostPlayback;
import com.nbbnbb.spw.navidrome.net.StreamServer;
import com.nbbnbb.spw.navidrome.net.Subsonic;
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint;
import com.xuncorp.spw.workshop.api.WorkshopApi;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 同步编排：连接校验 → 曲库导入 → 封面 → 歌单 → 正在播放/播放记录上报。
 *
 * <p>线程纪律：网络与编排跑在 {@code spw-nd-sync} / {@code spw-nd-net} 后台线程；所有碰宿主类的动作
 * （读当前曲目、装配拦截器、写库）都投递到 {@link HostWorker} 唯一宿主交互线程。
 */
public final class Sync {

    private static final String TAG = "sync";

    private static final AtomicBoolean running = new AtomicBoolean();
    private static volatile Subsonic client;
    private static volatile Covers covers;
    private static volatile Lyrics lyrics = new Lyrics();
    private static volatile Path dataDir;
    private static volatile String baseUrl;
    private static volatile Map<String, Model.Song> songsById = Map.of();
    private static volatile boolean connected;
    private static volatile Status status = new Status("尚未同步", 0L);
    private static volatile ExecutorService work;
    private static volatile ExecutorService net;

    // 播放镜像：扩展点回调只写这几个 volatile 字段（零 IO、零锁）
    private static volatile boolean playing;
    private static volatile long positionMs;
    private static volatile String state = "";

    private static final Tracker TRACKER = new Tracker();
    private static final Map<String, List<String>> PLAYLIST_SNAPSHOT = new ConcurrentHashMap<>();

    private Sync() {}

    public record Status(String summary, long at) {}

    private record Report(String songId, long startedAtMs, boolean submission) {}

    private record Flags(boolean nowPlaying, boolean scrobble, boolean playlists, boolean playCount, boolean covers) {}

    // ------------------------------------------------------------------ 生命周期

    public static void init(Path dir) {
        dataDir = dir;
        ensureExecutors();
    }

    private static synchronized void ensureExecutors() {
        if (work == null || work.isShutdown()) {
            work = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "spw-nd-sync");
                t.setDaemon(true);
                return t;
            });
        }
        if (net == null || net.isShutdown()) {
            net = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "spw-nd-net");
                t.setDaemon(true);
                return t;
            });
        }
    }

    public static boolean connected() {
        return connected;
    }

    public static Status status() {
        return status;
    }

    private static void setStatus(String summary) {
        status = new Status(summary, System.currentTimeMillis());
        Log.i(TAG, summary);
    }

    /** 连接并立即同步一轮（异步）。 */
    public static void connect(String address, String username, char[] password, boolean allowHttp) {
        ensureExecutors();
        ExecutorService w = work;
        if (w == null) return;
        w.submit(() -> {
            Subsonic fresh = null;
            try {
                fresh = new Subsonic(address, username, password, allowHttp);
                fresh.ping();
                Subsonic old = client;
                client = fresh;
                if (old != null) old.close();
                covers = new Covers(dataDir, fresh);
                lyrics.setClient(fresh);
                connected = true;
                int port = StreamServer.start(fresh);
                StreamServer server = StreamServer.get();
                baseUrl = server == null ? null : server.baseUrl();
                if (port <= 0) setStatus("本地流服务未启动：曲目地址不可用");
                HostWorker.get().submit(HostPlayback::arm);
                fullSync();
            } catch (Throwable t) {
                connected = false;
                if (fresh != null) {
                    try {
                        fresh.close();
                    } catch (Throwable ignored) {
                        // 忽略
                    }
                }
                setStatus("连接失败：" + brief(t));
            }
        });
    }

    public static void syncNow() {
        ensureExecutors();
        ExecutorService w = work;
        if (w == null) return;
        if (!connected) {
            setStatus("尚未连接：请先在配置页「连接并保存」");
            return;
        }
        w.submit(Sync::fullSync);
    }

    /** 断开：停流服务、关客户端；不撤销已写入曲库的行。 */
    public static void disconnect() {
        connected = false;
        Subsonic old = client;
        client = null;
        if (old != null) old.close();
        StreamServer.stop();
        baseUrl = null;
        lyrics.setClient(null);
        lyrics.clear();
        PLAYLIST_SNAPSHOT.clear();
        TRACKER.reset();
        songsById = Map.of();
        HostCastRegistry.clear();
        setStatus("已断开连接");
    }

    public static void stop() {
        disconnect();
        lyrics.shutdown();
        lyrics = new Lyrics();
        synchronized (Sync.class) {
            if (work != null) work.shutdownNow();
            if (net != null) net.shutdownNow();
            work = null;
            net = null;
        }
    }

    // ------------------------------------------------------------------ 播放回调（宿主线程，零 IO）

    public static void onState(String name) {
        state = name == null ? "" : name;
        if ("Ended".equals(state) || "Idle".equals(state)) playing = false;
    }

    public static void onPlaying(boolean isPlaying) {
        playing = isPlaying;
    }

    public static void onSeek(long position) {
        positionMs = position;
    }

    public static void onPosition(long position) {
        positionMs = position;
    }

    /** 歌词钩子：缓存命中直接返回；未命中时做一次有界同步抓取（钩子在宿主 IO 线程）。 */
    public static String lyricsFor(PlaybackExtensionPoint.MediaItem item) {
        long t0 = System.nanoTime();
        String how = "非本插件";
        String result = null;
        try {
            if (item == null) return null;
            String id = item.getId();
            if (id == null || !id.startsWith(Library.ID_PREFIX)) return null;
            String cached = lyrics.cached(id);
            if (cached != null) {
                how = "内存";
                result = cached;
            } else {
                how = "当场联网";
                result = lyrics.fetchNow(id);
            }
            return result;
        } catch (Throwable t) {
            how = "异常";
            return null;
        } finally {
            Perf.record("lyrics-hook", how + (result == null ? " 无歌词" : ""), System.nanoTime() - t0);
        }
    }

    // ------------------------------------------------------------------ 每秒 tick（在宿主交互线程上跑）

    public static void tick() {
        try {
            String songId = null;
            long durationMs = 0L;
            try {
                PlaybackExtensionPoint.MediaItem item = WorkshopApi.playback().getCurrentMediaItem();
                if (item != null) {
                    String id = item.getId();
                    if (id != null && id.startsWith(Library.ID_PREFIX)) {
                        songId = id.substring(Library.ID_PREFIX.length());
                    }
                    durationMs = item.getDuration();
                }
            } catch (Throwable denied) {
                // 没有 LIBRARY_READ 时退到「流服务最近被请求的那一首」
            }
            if (songId == null) {
                StreamServer server = StreamServer.get();
                String last = server == null ? null : server.lastSongId();
                if (last != null && System.currentTimeMillis() - server.lastRequestAt(last) < 300_000L) {
                    songId = last;
                }
            }
            if (songId != null) lyrics.prefetch(Library.ID_PREFIX + songId);

            boolean active = playing && songId != null && !"Ended".equals(state) && !"Idle".equals(state);
            List<Report> reports = TRACKER.sample(
                    songId, active, positionMs, durationMs, System.nanoTime() / 1_000_000L, System.currentTimeMillis());
            for (Report r : reports) dispatch(r);
        } catch (Throwable t) {
            Log.d(TAG, "tick 异常：" + t);
        }
    }

    /**
     * 兜底保活：拦截器清单已由 Hook 覆盖（{@link HostPlayback#hooked()} 为 false 时才补）；
     * 可读状态由 10 秒定时器负责（{@link #repairReadable()}）；投屏会话会整体替换远程媒体注册表，丢了就补登记。
     */
    public static void keepAlive() {
        try {
            if (!HostPlayback.hooked()) HostPlayback.arm();
            // 宿主开启投屏会话会整体替换远程媒体注册表；发现丢了就补登记
            StreamServer server = StreamServer.get();
            String base = server == null ? null : server.baseUrl();
            Model.Song sample = songsById.isEmpty() ? null : songsById.values().iterator().next();
            if (base != null
                    && sample != null
                    && !HostCastRegistry.stillRegistered(
                            Library.ID_PREFIX + sample.id(), base + "/cover/" + sample.id())) {
                registerCast(server);
            }
        } catch (Throwable t) {
            Log.d(TAG, "保活异常：" + t);
        }
    }

    /**
     * 宿主「刷新音乐库」会把读不到标签的远程行标成不可读；这里把它们恢复回来。
     * 按钮走的是 suspend 入口（宿主 Hook 挂不了），所以由 10 秒定时器调用；
     * 整体重建则由 {@code RepoService.rebuildMusicLibrary()} 的 Hook 额外触发一次。
     */
    public static void repairReadable() {
        try {
            if (Library.countUnreadable() > 0) {
                int repaired = Library.repairReadable();
                if (repaired > 0) Log.i(TAG, "已恢复 " + repaired + " 首远程曲目的可读状态（宿主刚刷新过曲库）");
            }
        } catch (Throwable t) {
            Log.d(TAG, "恢复可读状态异常：" + t);
        }
    }

    private static void dispatch(Report report) {
        Subsonic c = client;
        ExecutorService n = net;
        if (c == null || n == null) return;
        n.submit(() -> {
            try {
                Flags flags = readFlags();
                if (report.submission() ? !flags.scrobble() : !flags.nowPlaying()) return;
                c.scrobble(report.songId(), report.startedAtMs(), report.submission());
                Log.d(TAG, "已上报 " + (report.submission() ? "播放记录" : "正在播放") + "：" + report.songId());
            } catch (Throwable t) {
                Log.d(TAG, "上报失败：" + t);
            }
        });
    }

    // ------------------------------------------------------------------ 全量同步

    private static void fullSync() {
        if (!running.compareAndSet(false, true)) {
            Log.i(TAG, "已有同步在进行，本次跳过");
            return;
        }
        try {
            Subsonic c = client;
            if (c == null) {
                setStatus("尚未连接");
                return;
            }
            c.ping();
            Flags flags = readFlags();

            StreamServer server = StreamServer.get();
            if (server == null || server.baseUrl() == null) {
                StreamServer.start(c);
                server = StreamServer.get();
            }
            baseUrl = server == null ? null : server.baseUrl();
            if (baseUrl == null) {
                setStatus("本地流服务未启动，无法写入曲目地址");
                return;
            }
            HostWorker.get().submit(HostPlayback::arm);

            // 1) 拉专辑与曲目
            List<Map<String, Object>> albumHeaders = new ArrayList<>();
            int offset = 0;
            int size = 500;
            while (true) {
                List<Map<String, Object>> page = c.albumList("alphabeticalByName", size, offset);
                if (page.isEmpty()) break;
                albumHeaders.addAll(page);
                if (page.size() < size) break;
                offset += page.size();
                if (offset > 500_000) break;
            }
            Map<String, String> coverByAlbumId = new LinkedHashMap<>();
            for (Map<String, Object> header : albumHeaders) {
                String id = Json.str(header, "id");
                String cover = Json.str(header, "coverArt");
                if (!id.isBlank() && !cover.isBlank()) coverByAlbumId.put(id, cover);
            }

            List<Model.Song> songs = new ArrayList<>();
            ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "spw-nd-fetch");
                t.setDaemon(true);
                return t;
            });
            try {
                List<java.util.concurrent.Future<List<Model.Song>>> futures = new ArrayList<>();
                for (Map<String, Object> header : albumHeaders) {
                    String albumId = Json.str(header, "id");
                    if (albumId.isBlank()) continue;
                    futures.add(pool.submit(() -> {
                        List<Model.Song> out = new ArrayList<>();
                        try {
                            Map<String, Object> album = c.album(albumId);
                            for (Object o : Json.children(album, "song")) {
                                Model.Song s = Model.song(Json.obj(o));
                                if (!s.id().isBlank()) out.add(s);
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "专辑 " + albumId + " 拉取失败：" + brief(t));
                        }
                        return out;
                    }));
                }
                for (var f : futures) {
                    try {
                        songs.addAll(f.get());
                    } catch (Throwable t) {
                        Log.w(TAG, "专辑拉取异常：" + brief(t));
                    }
                }
            } finally {
                pool.shutdownNow();
            }

            // 2) 歌单引用的、但曲库里还没有的曲目先补齐
            List<Model.PlaylistInfo> serverPlaylists = new ArrayList<>();
            if (flags.playlists()) {
                Set<String> known = new LinkedHashSet<>();
                for (Model.Song s : songs) known.add(s.id());
                for (Map<String, Object> pl : c.playlists()) {
                    String id = Json.str(pl, "id");
                    if (id.isBlank()) continue;
                    Map<String, Object> detail = c.playlist(id);
                    List<String> ids = new ArrayList<>();
                    for (Object e : Json.children(detail, "entry")) {
                        String songId = Json.str(Json.obj(e), "id");
                        if (!songId.isBlank() && !ids.contains(songId)) ids.add(songId);
                    }
                    serverPlaylists.add(new Model.PlaylistInfo(id, Json.str(pl, "name"), List.copyOf(ids)));
                    for (String songId : ids) {
                        if (known.contains(songId)) continue;
                        try {
                            Model.Song extra = Model.song(c.song(songId));
                            if (!extra.id().isBlank()) {
                                songs.add(extra);
                                known.add(songId);
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "歌单曲目 " + songId + " 拉取失败：" + brief(t));
                        }
                    }
                }
            }

            if (songs.isEmpty()) {
                setStatus("Navidrome 曲库为空，未写入");
                return;
            }

            // 3) 专辑行（按曲目实际 album + albumArtist 归一，封面取专辑头）
            Map<String, Model.AlbumInfo> albumRows = new LinkedHashMap<>();
            for (Model.Song s : songs) {
                String cover = coverByAlbumId.getOrDefault(s.albumId(), s.coverArt());
                albumRows.putIfAbsent(
                        s.album() + "\u0000" + s.albumArtist(),
                        new Model.AlbumInfo(s.album(), s.albumArtist(), cover, s.year()));
            }

            // 4) 写曲库（宿主同连接）
            Library.WriteResult written =
                    Library.writeLibrary(dataDir, songs, new ArrayList<>(albumRows.values()), baseUrl, flags.playCount());
            if (!written.ok()) {
                setStatus("曲库同步" + written.summary());
                return;
            }
            server.allowAll(Library.ourSongIds());
            Map<String, Model.Song> byId = new LinkedHashMap<>();
            for (Model.Song s : songs) {
                if (s != null && s.id() != null && !s.id().isBlank()) byId.putIfAbsent(s.id(), s);
            }
            songsById = Map.copyOf(byId);
            server.setCoverProvider(Sync::coverBytesForSong);
            warmTrackCovers(new ArrayList<>(byId.values()));
            registerCast(server);

            // 5) 封面
            int coversApplied = 0;
            if (flags.covers() && covers != null) {
                coversApplied = applyCovers(c, albumRows.values());
            }

            // 6) 歌单（先回推宿主侧改动，再拉服务端状态）
            String playlistNote = "";
            if (flags.playlists()) {
                playlistNote = syncPlaylists(c, serverPlaylists);
            }

            setStatus("同步完成：" + written.summary()
                    + (coversApplied > 0 ? " / 封面 " + coversApplied : "")
                    + playlistNote);
        } catch (Throwable t) {
            Log.w(TAG, "同步失败：" + brief(t), t);
            setStatus("同步失败：" + brief(t));
        } finally {
            running.set(false);
        }
    }

    /** 行封面 Hook 与 /cover 端点共用：songId → 原图字节（未就绪返回 null）。 */
    public static byte[] coverBytesForSong(String songId) {
        try {
            Model.Song song = songsById.get(songId);
            Covers c = covers;
            if (song == null || c == null) return null;
            String coverArtId = song.coverArt();
            if (coverArtId == null || coverArtId.isBlank()) return null;
            return c.image(coverArtId);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 后台把曲目封面原图铺进本地缓存，行封面 Hook 与播放页封面就不必等网络。 */
    private static void warmTrackCovers(List<Model.Song> songs) {
        Covers c = covers;
        if (c == null || songs.isEmpty()) return;
        ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "spw-nd-cover-warm");
            t.setDaemon(true);
            return t;
        });
        try {
            for (Model.Song s : songs) {
                if (s.coverArt() == null || s.coverArt().isBlank()) continue;
                pool.submit(() -> {
                    try {
                        c.image(s.coverArt());
                    } catch (Throwable ignored) {
                        // 单张失败不影响其它
                    }
                });
            }
        } finally {
            pool.shutdown();
        }
    }

    /** 把曲目登记进宿主的远程媒体注册表：播放页封面与歌词由宿主原生加载。 */
    private static void registerCast(StreamServer server) {
        List<Model.Song> all = new ArrayList<>(songsById.values());
        String base = server == null ? null : server.baseUrl();
        if (all.isEmpty() || base == null) return;
        Map<String, String> lrc = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : lyrics.snapshot().entrySet()) {
            String id = e.getKey();
            if (id.startsWith(Library.ID_PREFIX)) lrc.put(id.substring(Library.ID_PREFIX.length()), e.getValue());
        }
        HostCastRegistry.registerAll(all, base, lrc);
    }

    private static int applyCovers(Subsonic c, java.util.Collection<Model.AlbumInfo> albums) {
        List<String[]> albumCovers = new ArrayList<>();
        List<String[]> artistCovers = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "spw-nd-cover");
            t.setDaemon(true);
            return t;
        });
        try {
            List<java.util.concurrent.Future<String[]>> albumFutures = new ArrayList<>();
            for (Model.AlbumInfo a : albums) {
                if (a.coverArt() == null || a.coverArt().isBlank()) continue;
                albumFutures.add(pool.submit(() -> new String[] {a.title(), a.artist(), covers.ensure(a.coverArt())}));
            }
            for (var f : albumFutures) {
                try {
                    String[] row = f.get();
                    if (row[2] != null) albumCovers.add(row);
                } catch (Throwable ignored) {
                    // 单张失败不影响其它
                }
            }
            List<java.util.concurrent.Future<String[]>> artistFutures = new ArrayList<>();
            for (Map<String, Object> artist : c.artists()) {
                String name = Json.str(artist, "name");
                String coverArt = Json.str(artist, "coverArt");
                if (name.isBlank() || coverArt.isBlank()) continue;
                artistFutures.add(pool.submit(() -> new String[] {name, covers.ensure(coverArt)}));
            }
            for (var f : artistFutures) {
                try {
                    String[] row = f.get();
                    if (row[1] != null) artistCovers.add(row);
                } catch (Throwable ignored) {
                    // 单张失败不影响其它
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "封面准备失败：" + brief(t));
        } finally {
            pool.shutdownNow();
        }
        return Library.applyCovers(albumCovers, artistCovers);
    }

    /** 歌单双向：宿主侧被改过就回推 Navidrome，否则以 Navidrome 为准覆盖宿主。 */
    private static String syncPlaylists(Subsonic c, List<Model.PlaylistInfo> serverPlaylists) {
        Map<String, Model.PlaylistInfo> server = new LinkedHashMap<>();
        for (Model.PlaylistInfo p : serverPlaylists) server.put(p.id(), p);

        int pushed = 0;
        for (Library.HostPlaylist host : Library.readOurPlaylists()) {
            Model.PlaylistInfo remote = server.get(host.navidromeId());
            if (remote == null) continue; // 服务端已删：保留宿主副本，不擅自删用户数据
            List<String> snapshot = PLAYLIST_SNAPSHOT.get(host.navidromeId());
            boolean hostEdited = snapshot != null && !snapshot.equals(host.songIds());
            if (hostEdited && !host.songIds().equals(remote.songIds())) {
                try {
                    List<Integer> removeIndexes = new ArrayList<>();
                    for (int i = 0; i < remote.songIds().size(); i++) {
                        if (!host.songIds().contains(remote.songIds().get(i))) removeIndexes.add(i);
                    }
                    List<String> add = new ArrayList<>();
                    for (String id : host.songIds()) {
                        if (!remote.songIds().contains(id)) add.add(id);
                    }
                    String name = host.title().isBlank() ? null : host.title();
                    c.updatePlaylist(host.navidromeId(), name, add, removeIndexes);
                    server.put(host.navidromeId(), new Model.PlaylistInfo(host.navidromeId(), host.title(), host.songIds()));
                    pushed++;
                } catch (IOException e) {
                    Log.w(TAG, "回推歌单 " + host.navidromeId() + " 失败：" + brief(e));
                }
            }
        }

        Library.WriteResult result = Library.writePlaylists(dataDir, new ArrayList<>(server.values()), baseUrl);
        if (!result.ok()) return " / 歌单" + result.summary();
        PLAYLIST_SNAPSHOT.clear();
        for (Model.PlaylistInfo p : server.values()) PLAYLIST_SNAPSHOT.put(p.id(), p.songIds());
        return " / 歌单 " + result.playlists() + " 个（关联 " + result.links() + "）"
                + (pushed > 0 ? "，回推 " + pushed + " 个" : "");
    }

    // ------------------------------------------------------------------ 配置

    private static Flags readFlags() {
        Flags[] out = new Flags[1];
        Runnable job = () -> {
            try {
                var manager = WorkshopApi.manager().createConfigManager();
                var config = manager.getConfig("sync.json");
                out[0] = new Flags(
                        config.get("sync.nowPlaying", true),
                        config.get("sync.scrobble", true),
                        config.get("sync.playlists", true),
                        config.get("sync.playCount", true),
                        config.get("sync.covers", true));
            } catch (Throwable t) {
                out[0] = new Flags(true, true, true, true, true);
            }
        };
        if (HostWorker.get().isOnWorkerThread()) {
            job.run();
        } else {
            HostWorker.get().submitAndAwait(job, 5000);
        }
        return out[0] != null ? out[0] : new Flags(true, true, true, true, true);
    }

    static String brief(Throwable t) {
        if (t == null) return "null";
        String msg = t.getMessage();
        String head = t.getClass().getSimpleName() + (msg == null ? "" : ": " + msg);
        return head.length() > 300 ? head.substring(0, 300) + "…" : head;
    }

    // ------------------------------------------------------------------ 有效收听计时

    /**
     * 有效收听计时与去重：位置增量与单调时钟间隔累计，排除停顿与跳转；
     * 达到「时长一半或 4 分钟，取小者」计一次播放，同一轮只计一次。
     *
     * <p>规则参考 Mystery00/spw-navidrome-plugin 的 playback/PlaybackTracker（MIT）。
     */
    private static final class Tracker {
        private String songId;
        private long lastTick;
        private long lastPos;
        private long listened;
        private long startedAt;
        private long lastNowPlaying;
        private boolean wasPlaying;
        private boolean announced;
        private boolean submitted;

        List<Report> sample(String id, boolean active, long pos, long durationMs, long mono, long epoch) {
            if (id == null) {
                reset();
                return List.of();
            }
            if (!active) {
                wasPlaying = false;
                lastTick = mono;
                lastPos = pos;
                return List.of();
            }
            if (!id.equals(songId) || pos + 2000 < lastPos) {
                // 换曲，或位置明显回退（重播/循环）：视为新一轮
                reset();
                songId = id;
                lastTick = mono;
                lastPos = pos;
            }
            List<Report> reports = new ArrayList<>(2);
            long elapsed = mono - lastTick;
            long progress = pos - lastPos;
            if (wasPlaying && elapsed > 0 && elapsed <= 3000 && progress > 0 && progress <= elapsed + 1000) {
                listened += Math.min(elapsed, progress);
            }
            if (!announced || !wasPlaying || mono - lastNowPlaying >= 60_000L) {
                if (!announced) startedAt = epoch;
                announced = true;
                lastNowPlaying = mono;
                reports.add(new Report(id, startedAt, false));
            }
            long threshold = durationMs > 0 ? Math.min((durationMs + 1) / 2, 240_000L) : 240_000L;
            if (!submitted && listened >= threshold) {
                submitted = true;
                reports.add(new Report(id, startedAt, true));
            }
            wasPlaying = true;
            lastTick = mono;
            lastPos = pos;
            return reports;
        }

        void reset() {
            songId = null;
            lastTick = 0;
            lastPos = 0;
            listened = 0;
            startedAt = 0;
            lastNowPlaying = 0;
            wasPlaying = false;
            announced = false;
            submitted = false;
        }
    }
}
