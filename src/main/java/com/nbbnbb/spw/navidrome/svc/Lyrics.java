package com.nbbnbb.spw.navidrome.svc;

import com.nbbnbb.spw.navidrome.core.Json;
import com.nbbnbb.spw.navidrome.core.Log;
import com.nbbnbb.spw.navidrome.net.Subsonic;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 歌词：宿主三个歌词钩子都跑在它的回调线程上，所以钩子里只能做<b>纯内存查表</b>；
 * 真正的抓取提前在后台线程完成（换曲时预取）。
 */
public final class Lyrics {

    private static final String TAG = "lyrics";

    private final Map<String, String> cache = new ConcurrentHashMap<>();
    private final Map<String, Boolean> pending = new ConcurrentHashMap<>();
    /** 已经当场抓过一次的曲目（失败后不再重试，避免三个钩子各打一次网络）。 */
    private final Map<String, Boolean> attempted = new ConcurrentHashMap<>();
    private final ExecutorService fetcher = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "spw-nd-lyrics");
        t.setDaemon(true);
        return t;
    });
    private volatile Subsonic client;
    private volatile boolean stopped;

    public void setClient(Subsonic client) {
        this.client = client;
    }

    /** 钩子里调用：纯内存读，绝不联网/写盘/取锁。 */
    public String cached(String hostTrackId) {
        return hostTrackId == null ? null : cache.get(hostTrackId);
    }

    /**
     * 钩子里调用：缓存未命中时做一次<b>有界</b>同步抓取（宿主歌词钩子跑在 IO 线程）。
     *
     * <p>宿主只在换曲那一刻问一次歌词，之后不会因为我们后来拿到歌词而重问；所以这里必须当场给结果，
     * 否则用户看到的就是「无歌词」。同一曲目只真正抓一次，失败后不再重试，避免三个钩子各打一次网络。
     */
    public String fetchNow(String hostTrackId) {
        if (hostTrackId == null || !hostTrackId.startsWith(Library.ID_PREFIX) || stopped) return null;
        String cached = cache.get(hostTrackId);
        if (cached != null) return cached;
        if (attempted.putIfAbsent(hostTrackId, Boolean.TRUE) != null) return null;
        Subsonic active = client;
        if (active == null) return null;
        try {
            String songId = hostTrackId.substring(Library.ID_PREFIX.length());
            Map<String, Object> list = active.lyricsBySongId(songId, 2000, 3000);
            String lrc = list == null ? null : toLrc(list);
            if (lrc != null && !lrc.isBlank()) {
                cache.put(hostTrackId, lrc);
                Log.i(TAG, "歌词就绪：" + hostTrackId + "（" + lrc.split("\n").length + " 行）");
                return lrc;
            }
            return null;
        } catch (Throwable t) {
            Log.d(TAG, "歌词抓取失败（" + hostTrackId + "）：" + t);
            return null;
        }
    }

    /** 后台预取（幂等，同一曲目只抓一次）。 */
    public void prefetch(String hostTrackId) {
        if (hostTrackId == null || !hostTrackId.startsWith(Library.ID_PREFIX) || stopped) return;
        if (cache.containsKey(hostTrackId)) return;
        if (pending.putIfAbsent(hostTrackId, Boolean.TRUE) != null) return;
        try {
            fetcher.submit(() -> {
                try {
                    Subsonic active = client;
                    if (active == null) return;
                    String songId = hostTrackId.substring(Library.ID_PREFIX.length());
                    Map<String, Object> list = active.lyricsBySongId(songId);
                    String lrc = list == null ? null : toLrc(list);
                    if (lrc != null && !lrc.isBlank()) {
                        cache.put(hostTrackId, lrc);
                        Log.d(TAG, "歌词就绪：" + hostTrackId + "（" + lrc.length() + " 字符）");
                    }
                } catch (Throwable t) {
                    Log.d(TAG, "歌词抓取失败：" + t);
                } finally {
                    pending.remove(hostTrackId);
                }
            });
        } catch (Throwable t) {
            pending.remove(hostTrackId);
        }
    }

    public void clear() {
        cache.clear();
        pending.clear();
        attempted.clear();
    }

    public void shutdown() {
        stopped = true;
        cache.clear();
        pending.clear();
        attempted.clear();
        fetcher.shutdownNow();
    }

    public int cachedCount() {
        return cache.size();
    }

    /** 当前缓存快照：宿主曲目 id（nd-<songId>）→ LRC 文本。 */
    public Map<String, String> snapshot() {
        return Map.copyOf(cache);
    }

    /** OpenSubsonic 结构化歌词 → LRC 文本；无时间轴时返回纯文本行。 */
    public static String toLrc(Map<String, Object> lyricsList) {
        List<Object> structured = Json.children(lyricsList, "structuredLyrics");
        Map<String, Object> chosen = null;
        for (Object o : structured) {
            Map<String, Object> m = Json.obj(o);
            if (chosen == null) chosen = m;
            if (Json.bool(m, "synced")) {
                chosen = m;
                break;
            }
        }
        if (chosen == null) return null;
        StringBuilder out = new StringBuilder();
        for (Object o : Json.children(chosen, "line")) {
            Map<String, Object> line = Json.obj(o);
            String value = Json.str(line, "value");
            long start = Json.num(line, "start");
            if (start > 0) {
                long minutes = start / 60000L;
                long seconds = (start % 60000L) / 1000L;
                long hundredths = (start % 1000L) / 10L;
                out.append(String.format("[%02d:%02d.%02d]", minutes, seconds, hundredths));
            }
            out.append(value).append('\n');
        }
        return out.toString();
    }
}
