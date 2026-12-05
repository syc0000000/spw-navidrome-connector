package com.nbbnbb.spw.navidrome.svc;

import com.nbbnbb.spw.navidrome.core.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 从 Navidrome JSON 归一出来的数据模型。 */
public final class Model {

    private Model() {}

    /**
     * 一首歌。
     *
     * @param number 宿主口径：光盘号 × 1000 + 曲目号
     */
    public record Song(
            String id,
            String title,
            String artist,
            String album,
            String albumArtist,
            String genre,
            int year,
            int number,
            long durationMs,
            long size,
            int bitrate,
            int sampleRate,
            int bitDepth,
            String coverArt,
            String albumId,
            List<String> artists,
            List<String> albumArtists,
            int playCount) {}

    /** 一个专辑（宿主 Album 行按 title + artist 派生）。 */
    public record AlbumInfo(String title, String artist, String coverArt, int year) {}

    /** 一个 Navidrome 歌单。 */
    public record PlaylistInfo(String id, String name, List<String> songIds) {}

    public static Song song(Map<String, Object> m) {
        String id = Json.str(m, "id");
        String title = text(Json.str(m, "title"), "未知曲目");
        String album = text(Json.str(m, "album"), "未知专辑");
        List<String> artists = names(m, "artists", "artist");
        List<String> albumArtists = names(m, "albumArtists", "albumArtist");
        String artist = artists.isEmpty() ? text(Json.str(m, "artist"), "未知艺术家") : String.join("/", artists);
        String albumArtist = albumArtists.isEmpty() ? artist : String.join("/", albumArtists);
        String genre = genre(m);
        int year = (int) Json.num(m, "year");
        int track = (int) Json.num(m, "track");
        int disc = (int) Json.num(m, "discNumber");
        int number = track <= 0 ? 0 : (Math.max(disc, 0) * 1000 + track);
        long durationMs = Math.max(0L, Json.num(m, "duration")) * 1000L;
        long size = Math.max(0L, Json.num(m, "size"));
        int bitrate = (int) Json.num(m, "bitRate");
        int sampleRate = (int) firstNonZero(Json.num(m, "samplingRate"), Json.num(m, "sampleRate"));
        int bitDepth = (int) firstNonZero(Json.num(m, "bitDepth"), Json.num(m, "bitsPerSample"));
        return new Song(
                id,
                title,
                artist,
                album,
                albumArtist,
                genre,
                year,
                number,
                durationMs,
                size,
                bitrate,
                sampleRate,
                bitDepth,
                Json.str(m, "coverArt"),
                Json.str(m, "albumId"),
                artists,
                albumArtists,
                (int) Json.num(m, "playCount"));
    }

    /** 艺术家名列表：优先 OpenSubsonic 的结构化数组，退回单值字段。 */
    private static List<String> names(Map<String, Object> m, String arrayKey, String singleKey) {
        List<String> out = new ArrayList<>();
        for (Object o : Json.children(m, arrayKey)) {
            String name = Json.str(Json.obj(o), "name");
            if (!name.isBlank() && !out.contains(name)) out.add(name);
        }
        if (out.isEmpty()) {
            String single = Json.str(m, singleKey);
            if (!single.isBlank()) {
                for (String part : single.split("[/;]")) {
                    String t = part.trim();
                    if (!t.isEmpty() && !out.contains(t)) out.add(t);
                }
            }
        }
        return List.copyOf(out);
    }

    /** 曲风原始文本：优先 genres 数组，退回 genre 字段。 */
    private static String genre(Map<String, Object> m) {
        List<String> parts = new ArrayList<>();
        for (Object o : Json.children(m, "genres")) {
            String name = o instanceof Map<?, ?> map ? Json.str(Json.obj(map), "name") : String.valueOf(o);
            if (!name.isBlank() && !parts.contains(name)) parts.add(name);
        }
        if (parts.isEmpty()) {
            String single = Json.str(m, "genre");
            if (!single.isBlank()) parts.add(single.trim());
        }
        return String.join(";", parts);
    }

    public static AlbumInfo album(Map<String, Object> m) {
        String title = text(Json.str(m, "name"), text(Json.str(m, "album"), "未知专辑"));
        String artist = text(Json.str(m, "artist"), text(Json.str(m, "albumArtist"), "未知艺术家"));
        return new AlbumInfo(title, artist, Json.str(m, "coverArt"), (int) Json.num(m, "year"));
    }

    public static String text(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static long firstNonZero(long a, long b) {
        return a != 0 ? a : b;
    }
}
