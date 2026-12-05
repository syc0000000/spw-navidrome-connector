package com.nbbnbb.spw.navidrome.host;

import com.nbbnbb.spw.navidrome.core.Log;
import com.nbbnbb.spw.navidrome.svc.Library;
import com.nbbnbb.spw.navidrome.svc.Model;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 播放页封面与歌词：登记宿主的远程媒体注册表 {@code CastMediaRegistry}（零 Hook）。
 *
 * <p>宿主对「远程/投屏曲目」本来就有自己的登记机制：{@code PlaybackService} 取播放页封面时先问
 * {@code CastMediaRegistry.coverUrlFor(曲目位置)}，有就 {@code loadCover()} 走 HTTP 自己拉；
 * 取歌词时问 {@code lyricsFor(曲目位置)}。注册表由
 * {@code replaceQueue$Voxzen_composeApp(List<RemoteTrack>, Map<sourceId, location>)} 整体替换，
 * 键是<b>曲目位置</b>（也就是我们写进 {@code Track.path} 的回环流地址）。
 *
 * <p>所以插件只要把自己的曲目按这个结构登记一次，播放页封面与歌词就都由宿主原生完成——
 * 不需要注入位图、不需要改 UI、不需要 Compose Hook。
 *
 * <p>注意：宿主开启投屏会话时会调用同一个方法整体替换注册表，所以需要周期复查并补登记。
 */
public final class HostCastRegistry {

    private static final String TAG = "cast-registry";
    private static final String CLS_REGISTRY = "com.xuncorp.voxzen.cast.CastMediaRegistry";
    private static final String CLS_REMOTE_TRACK = "com.xuncorp.voxzen.service.realtime.RemoteTrack";
    private static final int MAX_ENTRIES = 10_000;

    private HostCastRegistry() {}

    /**
     * 登记全部曲目（宿主交互线程上调用）。
     *
     * @param songs   本插件的曲目
     * @param baseUrl 回环流服务地址
     * @param lyrics  songId → LRC 文本（可为 null）
     * @return 一行中文摘要
     */
    public static String registerAll(List<Model.Song> songs, String baseUrl, Map<String, String> lyrics) {
        if (songs == null || songs.isEmpty() || baseUrl == null) return "没有可登记的曲目";
        try {
            Class<?> registryCls = Class.forName(CLS_REGISTRY, false, HostCastRegistry.class.getClassLoader());
            Object registry = registryCls.getField("INSTANCE").get(null);
            Class<?> trackCls = Class.forName(CLS_REMOTE_TRACK, false, HostCastRegistry.class.getClassLoader());
            Constructor<?> ctor = trackCls.getConstructor(
                    String.class, String.class, String.class, String.class, String.class,
                    long.class, String.class, byte[].class, String.class);
            Method replace = registryCls.getMethod("replaceQueue$Voxzen_composeApp", List.class, Map.class);
            replace.setAccessible(true);

            List<Object> tracks = new ArrayList<>();
            Map<String, String> sourceToKey = new LinkedHashMap<>();
            for (Model.Song s : songs) {
                if (tracks.size() >= MAX_ENTRIES) break;
                // 注册表的键是媒体项的 id（宿主用 PiscesMediaItem 的 id 查表），不是路径；
                // 曲库行的 id 就是 Library.ID_PREFIX + songId。
                String key = Library.ID_PREFIX + s.id();
                String coverUrl = baseUrl + "/cover/" + s.id();
                String lrc = lyrics == null ? null : lyrics.get(s.id());
                tracks.add(ctor.newInstance(
                        s.id(), s.title(), s.artist(), s.album(), s.albumArtist(),
                        s.durationMs(), lrc, null, coverUrl));
                sourceToKey.put(s.id(), key);
            }
            replace.invoke(registry, tracks, sourceToKey);
            String summary = "已登记远程曲目 " + tracks.size() + " 首（封面与歌词由宿主原生加载）";
            Log.i(TAG, summary);
            return summary;
        } catch (Throwable t) {
            String why = "登记远程曲目失败：" + HostDb.brief(t);
            Log.w(TAG, why, t);
            return why;
        }
    }

    /** 注册表里某个位置是否仍指向我们的封面地址（用于判断是否需要补登记）。 */
    public static boolean stillRegistered(String location, String expectedCoverUrl) {
        try {
            Class<?> registryCls = Class.forName(CLS_REGISTRY, false, HostCastRegistry.class.getClassLoader());
            Object registry = registryCls.getField("INSTANCE").get(null);
            Method coverUrlFor = registryCls.getMethod("coverUrlFor", String.class);
            Object value = coverUrlFor.invoke(registry, location);
            return expectedCoverUrl.equals(value);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void clear() {
        try {
            Class<?> registryCls = Class.forName(CLS_REGISTRY, false, HostCastRegistry.class.getClassLoader());
            Object registry = registryCls.getField("INSTANCE").get(null);
            registryCls.getMethod("clear").invoke(registry);
        } catch (Throwable t) {
            Log.d(TAG, "清空注册表失败：" + t);
        }
    }
}
