package com.nbbnbb.spw.navidrome.svc;

import com.nbbnbb.spw.navidrome.core.Log;
import com.nbbnbb.spw.navidrome.host.HostDb;
import com.nbbnbb.spw.navidrome.host.HostGenres;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 宿主曲库写入器：把 Navidrome 的曲目、专辑、艺术家、曲风与歌单写成宿主自己的库行，
 * 让它们直接出现在宿主的「歌曲 / 专辑 / 艺术家 / 曲风 / 歌单」原生页面里。
 *
 * <p><b>写入契约</b>（受控写入）：
 * <ul>
 *   <li>只碰 {@code id} 以 {@link #ID_PREFIX} / {@link #PLAYLIST_PREFIX} 开头的行，宿主原有行一个字节都不动；</li>
 *   <li>一律走宿主自己的 Room 连接（见 {@link HostDb}），否则宿主 UI 不会即时刷新；</li>
 *   <li>写前自动备份 {@code spw.db}(+WAL/SHM)；{@link #purge} 可一键撤销；</li>
 *   <li>任何失败只降级为「本轮同步失败」，绝不影响宿主运行。</li>
 * </ul>
 *
 * <p>表结构与歌单行布局（{@code SyncTrack} / {@code PlaylistTrack} / {@code SyncScope}）参考
 * FUFUTPR/spw-netease-plugin 的 svc/NativeLibrary 与 svc/PlaylistLinks（MIT）。
 */
public final class Library {

    private static final String TAG = "library";

    /** 曲目行 id 前缀（宿主自己的 id 是 UUID，不会撞）。 */
    public static final String ID_PREFIX = "nd-";
    /** 歌单行 id 前缀。 */
    public static final String PLAYLIST_PREFIX = ID_PREFIX + "pl-";

    /**
     * 曲目 {@code modifiedTime} 的钉住值。
     *
     * <p>宿主行封面缓存键逐字含 {@code modifiedTime}；每轮同步写「当前时间」会让键漂移，
     * 宿主按新键取图取不到就写一条 0 字节负缓存，封面当场消失。写常量则跨同步、跨会话稳定。
     */
    public static final long PINNED_MODIFIED_TIME = 1735689600000L;

    private static final String TRACK_UPSERT =
            "INSERT INTO Track (id,title,artist,album,albumArtist,genre,year,number,isFavorite,playCount,`order`,"
                    + "path,readable,size,addedTime,modifiedTime,coverRevision,duration,bitsPerSample,sampleRate,"
                    + "bitrate,audioHash,trackGain,trackPeak,albumGain,albumPeak) "
                    + "VALUES (?,?,?,?,?,?,?,?,0,?,?,?,1,?,?,?,0,?,?,?,?,'',0,1,0,1) "
                    + "ON CONFLICT(id) DO UPDATE SET title=excluded.title, artist=excluded.artist, album=excluded.album,"
                    + " albumArtist=excluded.albumArtist, genre=excluded.genre, year=excluded.year,"
                    + " number=excluded.number, `order`=excluded.`order`, path=excluded.path, readable=1,"
                    + " size=excluded.size, modifiedTime=excluded.modifiedTime, duration=excluded.duration,"
                    + " bitsPerSample=excluded.bitsPerSample, sampleRate=excluded.sampleRate, bitrate=excluded.bitrate,"
                    + " playCount=CASE WHEN Track.playCount < excluded.playCount THEN excluded.playCount"
                    + " ELSE Track.playCount END";

    private static final String ALBUM_UPSERT =
            "INSERT INTO Album (title,artist,cover,coverModifiedTime,coverRevision,year,about,isFavorite,trackCount) "
                    + "VALUES (?,?,'',0,0,?,'',0,?) "
                    + "ON CONFLICT(title,artist) DO UPDATE SET year=excluded.year, trackCount=excluded.trackCount";

    private static final String ARTIST_UPSERT =
            "INSERT INTO Artist (name,isAlbumArtist,cover,coverModifiedTime,coverRevision,about,website,isFavorite,isUserEdited) "
                    + "VALUES (?,?,'',0,0,'','',0,0) "
                    + "ON CONFLICT(name) DO UPDATE SET isAlbumArtist=CASE WHEN Artist.isAlbumArtist=1 THEN 1"
                    + " ELSE excluded.isAlbumArtist END";

    private static final String GENRE_INSERT = "INSERT OR IGNORE INTO Genre (major,tag) VALUES (?,?)";

    private static final String SYNC_SCOPE_INSERT =
            "INSERT INTO SyncScope (id,provider,status,containerIdentifier,environment,userRecordName,datasetId,"
                    + "recordZoneName,sessionId,engineStateData,lastSequenceNumber,initialSyncPhase,initialSyncCursor,"
                    + "blockingReason) VALUES ('local','None','LocalOnly','','NotConfigured','','','','',X'',0,"
                    + "'NotStarted','','None') ON CONFLICT(id) DO NOTHING";

    private static final String PLAYLIST_UPSERT =
            "INSERT INTO Playlist (id,title,coverModifiedTime,isUserEditedCover,description,createdTime,`order`,"
                    + "trackSort,trackSortDescending,scopeId,syncId,positionKey,mergeStateData) "
                    + "VALUES (?,?,0,0,?,?,?,0,0,'local',?,X'',X'') "
                    + "ON CONFLICT(id) DO UPDATE SET title=excluded.title, description=excluded.description";

    private static final String SYNC_TRACK_UPSERT =
            "INSERT INTO SyncTrack (id,scopeId,syncId,title,artist,album,albumArtist,genre,year,number,isFavorite,"
                    + "audioHash,duration,primaryTrackId,playbackTrackId,bindingEvidenceData,mergeStateData) "
                    + "SELECT id,'local',?,title,artist,album,albumArtist,genre,year,number,isFavorite,audioHash,"
                    + "duration,id,id,X'',X'' FROM Track WHERE id=? "
                    + "ON CONFLICT(id) DO UPDATE SET title=excluded.title, artist=excluded.artist,"
                    + " album=excluded.album, albumArtist=excluded.albumArtist, duration=excluded.duration";

    private static final String PLAYLIST_TRACK_INSERT =
            "INSERT INTO PlaylistTrack (playlistId,syncTrackId,addedTime,`order`,scopeId,syncId,isRemoved,"
                    + "positionKey,mergeStateData) VALUES (?,?,?,?,'local',?,0,X'',X'') "
                    + "ON CONFLICT(playlistId,syncTrackId) DO UPDATE SET `order`=excluded.`order`, isRemoved=0";

    private Library() {}

    public record WriteResult(int tracks, int albums, int artists, int genres, int playlists, int links, String error) {
        public boolean ok() {
            return error == null;
        }

        public String summary() {
            if (!ok()) return "失败：" + error;
            return "曲目 " + tracks + " / 专辑 " + albums + " / 艺术家 " + artists + " / 曲风 " + genres
                    + " / 歌单 " + playlists + "（关联 " + links + "）";
        }
    }

    /** 宿主里我们当前的一个歌单（用于回推 Navidrome）。 */
    public record HostPlaylist(String navidromeId, String title, List<String> songIds) {}

    // ------------------------------------------------------------------ 曲库写入

    /**
     * 把曲目与专辑写进宿主曲库。
     *
     * @param baseUrl 本地流服务地址（写入 {@code Track.path}）
     */
    public static WriteResult writeLibrary(
            Path dataDir,
            List<Model.Song> songs,
            List<Model.AlbumInfo> albums,
            String baseUrl,
            boolean importPlayCount) {
        if (songs == null || songs.isEmpty()) {
            return new WriteResult(0, 0, 0, 0, 0, 0, "没有可写入的曲目");
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            return new WriteResult(0, 0, 0, 0, 0, 0, "本地流服务未启动，无法写入曲目地址");
        }
        if (!HostDb.available()) {
            return new WriteResult(0, 0, 0, 0, 0, 0, "宿主曲库不可写：" + HostDb.dbPath());
        }
        HostDb.backupOnce(dataDir, "sync");
        try {
            WriteResult result = HostDb.onHost(sql -> writeOn(sql, songs, albums, baseUrl, importPlayCount), true);
            if (result == null) {
                return new WriteResult(0, 0, 0, 0, 0, 0, "宿主连接不可用（本轮未写入）；请重启宿主后重试");
            }
            Log.i(TAG, "曲库写入完成：" + result.summary());
            return result;
        } catch (Exception e) {
            Log.w(TAG, "曲库写入失败（本轮已回滚）：" + HostDb.brief(e), e);
            return new WriteResult(0, 0, 0, 0, 0, 0, "写库失败：" + HostDb.brief(e));
        }
    }

    private static WriteResult writeOn(
            HostDb.Sql sql,
            List<Model.Song> songs,
            List<Model.AlbumInfo> albums,
            String baseUrl,
            boolean importPlayCount)
            throws Exception {
        long now = System.currentTimeMillis();
        long order = sql.queryLong("SELECT COALESCE(MAX(`order`),0)+1 FROM Track");
        Map<String, Model.AlbumInfo> albumRows = new LinkedHashMap<>();
        if (albums != null) {
            for (Model.AlbumInfo a : albums) {
                if (a == null) continue;
                albumRows.putIfAbsent(albumKey(a.title(), a.artist()), a);
            }
        }
        Set<String> artistNames = new LinkedHashSet<>();
        Set<String> albumArtistNames = new LinkedHashSet<>();
        Set<String> genreKeys = new LinkedHashSet<>();
        Map<String, Model.Song> unique = new LinkedHashMap<>();
        for (Model.Song s : songs) {
            if (s != null && s.id() != null && !s.id().isBlank()) unique.putIfAbsent(s.id(), s);
        }

        int tracks = 0;
        for (Model.Song s : unique.values()) {
            String trackId = ID_PREFIX + s.id();
            String path = baseUrl + "/nd/" + s.id();
            int n = sql.execUpdate(
                    TRACK_UPSERT,
                    trackId,
                    s.title(),
                    s.artist(),
                    s.album(),
                    s.albumArtist(),
                    s.genre(),
                    s.year(),
                    s.number(),
                    importPlayCount ? Math.max(0, s.playCount()) : 0,
                    order++,
                    path,
                    s.size(),
                    now,
                    PINNED_MODIFIED_TIME,
                    s.durationMs(),
                    s.bitDepth(),
                    s.sampleRate(),
                    (double) s.bitrate());
            if (n != 1) throw new IllegalStateException("曲目行写入未生效：" + trackId);

            sql.execUpdate("DELETE FROM TrackArtist WHERE trackId=?", trackId);
            for (String a : s.artists()) {
                if (a == null || a.isBlank()) continue;
                artistNames.add(a);
                sql.execUpdate(ARTIST_UPSERT, a, 0L);
                sql.execUpdate(
                        "INSERT OR IGNORE INTO TrackArtist (trackId,artist,isAlbumArtist,isPerformingArtist)"
                                + " VALUES (?,?,0,1)",
                        trackId,
                        a);
            }
            for (String a : s.albumArtists()) {
                if (a == null || a.isBlank()) continue;
                albumArtistNames.add(a);
                artistNames.add(a);
                sql.execUpdate(ARTIST_UPSERT, a, 1L);
                sql.execUpdate(
                        "INSERT OR IGNORE INTO TrackArtist (trackId,artist,isAlbumArtist,isPerformingArtist)"
                                + " VALUES (?,?,1,0)",
                        trackId,
                        a);
            }

            for (String[] genre : HostGenres.map(s.genre())) {
                String key = genre[0] + "\u0000" + genre[1];
                if (genreKeys.add(key)) sql.execUpdate(GENRE_INSERT, genre[0], genre[1]);
            }

            albumRows.putIfAbsent(
                    albumKey(s.album(), s.albumArtist()),
                    new Model.AlbumInfo(s.album(), s.albumArtist(), s.coverArt(), s.year()));
            tracks++;
        }

        for (Model.AlbumInfo a : albumRows.values()) {
            long count = sql.queryLong(
                    "SELECT COUNT(*) FROM Track WHERE album=? AND albumArtist=?", a.title(), a.artist());
            sql.execUpdate(ALBUM_UPSERT, a.title(), a.artist(), a.year(), count);
        }

        return new WriteResult(tracks, albumRows.size(), artistNames.size(), genreKeys.size(), 0, 0, null);
    }

    // ------------------------------------------------------------------ 封面

    /**
     * 把封面桩挂到 Album / Artist 行上。
     *
     * @param albumCovers  每项 {title, artist, fileUri}
     * @param artistCovers 每项 {name, fileUri}
     */
    public static int applyCovers(List<String[]> albumCovers, List<String[]> artistCovers) {
        if ((albumCovers == null || albumCovers.isEmpty()) && (artistCovers == null || artistCovers.isEmpty())) {
            return 0;
        }
        try {
            Integer n = HostDb.onHost(sql -> {
                long now = System.currentTimeMillis();
                int updated = 0;
                if (albumCovers != null) {
                    for (String[] c : albumCovers) {
                        if (c == null || c.length < 3 || c[2] == null || c[2].isBlank()) continue;
                        updated += sql.execUpdate(
                                "UPDATE Album SET cover=?, coverModifiedTime=?, coverRevision=coverRevision+1"
                                        + " WHERE title=? AND artist=?",
                                c[2],
                                now,
                                c[0],
                                c[1]);
                    }
                }
                if (artistCovers != null) {
                    for (String[] c : artistCovers) {
                        if (c == null || c.length < 2 || c[1] == null || c[1].isBlank()) continue;
                        updated += sql.execUpdate(
                                "UPDATE Artist SET cover=?, coverModifiedTime=?, coverRevision=coverRevision+1"
                                        + " WHERE name=?",
                                c[1],
                                now,
                                c[0]);
                    }
                }
                return updated;
            }, true);
            return n == null ? 0 : n;
        } catch (Exception e) {
            Log.w(TAG, "封面写入失败：" + HostDb.brief(e));
            return 0;
        }
    }

    // ------------------------------------------------------------------ 歌单

    /** 把 Navidrome 歌单写成宿主歌单行（只动本插件前缀下的行）。 */
    public static WriteResult writePlaylists(Path dataDir, List<Model.PlaylistInfo> playlists, String baseUrl) {
        if (playlists == null || playlists.isEmpty()) return new WriteResult(0, 0, 0, 0, 0, 0, null);
        if (!HostDb.available()) {
            return new WriteResult(0, 0, 0, 0, 0, 0, "宿主曲库不可写：" + HostDb.dbPath());
        }
        HostDb.backupOnce(dataDir, "playlists");
        try {
            WriteResult result = HostDb.onHost(sql -> writePlaylistsOn(sql, playlists), true);
            if (result == null) {
                return new WriteResult(0, 0, 0, 0, 0, 0, "宿主连接不可用（歌单未写入）；请重启宿主后重试");
            }
            Log.i(TAG, "歌单写入完成：" + result.summary());
            return result;
        } catch (Exception e) {
            Log.w(TAG, "歌单写入失败（本轮已回滚）：" + HostDb.brief(e), e);
            return new WriteResult(0, 0, 0, 0, 0, 0, "歌单写入失败：" + HostDb.brief(e));
        }
    }

    private static WriteResult writePlaylistsOn(HostDb.Sql sql, List<Model.PlaylistInfo> playlists) throws Exception {
        boolean modern = hasColumn(sql, "PlaylistTrack", "syncTrackId");
        if (!modern) {
            return new WriteResult(0, 0, 0, 0, 0, 0, "宿主歌单表结构不受支持（缺少 syncTrackId），未写入歌单");
        }
        sql.execUpdate(SYNC_SCOPE_INSERT);
        if (sql.queryLong("SELECT COUNT(*) FROM SyncScope WHERE id='local' AND provider='None' AND status='LocalOnly'") == 0) {
            return new WriteResult(0, 0, 0, 0, 0, 0, "宿主本地歌单作用域不可用，未写入歌单");
        }

        long now = System.currentTimeMillis();
        long order = sql.queryLong("SELECT COALESCE(MAX(`order`),0)+1 FROM Playlist");
        int written = 0;
        int links = 0;
        for (Model.PlaylistInfo pl : playlists) {
            if (pl == null || pl.id() == null || pl.id().isBlank()) continue;
            String playlistId = PLAYLIST_PREFIX + pl.id();
            // 拒绝覆盖带宿主云同步/合并状态的行
            boolean hostOwned = !sql.queryStrings(
                            "SELECT id FROM Playlist WHERE id=? AND (scopeId!='local' OR length(mergeStateData)>0)",
                            playlistId)
                    .isEmpty();
            if (hostOwned) {
                Log.w(TAG, "歌单含宿主云同步状态，跳过：" + playlistId);
                continue;
            }
            String title = Model.text(pl.name(), "未命名歌单");
            String playlistSyncId = stable("urn:com.xuncorp:sync:legacy-v34:playlist:" + playlistId);
            boolean exists = !sql.queryStrings("SELECT id FROM Playlist WHERE id=?", playlistId).isEmpty();
            sql.execUpdate(
                    PLAYLIST_UPSERT,
                    playlistId,
                    title,
                    "Navidrome 歌单 · 由「Navidrome 曲库连接器」同步",
                    now,
                    exists ? 0L : order++,
                    playlistSyncId);

            sql.execUpdate("DELETE FROM PlaylistTrack WHERE playlistId=?", playlistId);
            int position = 0;
            for (String songId : pl.songIds()) {
                if (songId == null || songId.isBlank()) continue;
                String trackId = ID_PREFIX + songId;
                if (sql.queryStrings("SELECT id FROM Track WHERE id=?", trackId).isEmpty()) {
                    // 曲目不在曲库里（例如属于未导入的其它音乐库）：跳过，不写孤儿关联
                    continue;
                }
                sql.execUpdate(SYNC_TRACK_UPSERT, stable("urn:com.xuncorp:sync:legacy-v34:entry:" + trackId), trackId);
                String memberId = stable("urn:com.xuncorp:sync:member-v1:" + playlistSyncId + ":"
                        + stable("urn:com.xuncorp:sync:legacy-v34:entry:" + trackId));
                int n = sql.execUpdate(PLAYLIST_TRACK_INSERT, playlistId, trackId, now, position, memberId);
                if (n != 1) throw new IllegalStateException("歌单关联写入未生效：" + playlistId + " / " + trackId);
                position++;
                links++;
            }
            written++;
        }
        return new WriteResult(0, 0, 0, 0, written, links, null);
    }

    /** 读回宿主里属于本插件的歌单（按当前顺序），用于回推 Navidrome。 */
    public static List<HostPlaylist> readOurPlaylists() {
        try {
            List<HostPlaylist> out = HostDb.onHost(sql -> {
                List<HostPlaylist> list = new ArrayList<>();
                List<String> ids = sql.queryStrings("SELECT id FROM Playlist WHERE id GLOB ?", PLAYLIST_PREFIX + "*");
                for (String playlistId : ids) {
                    String title = sql.queryStrings("SELECT title FROM Playlist WHERE id=?", playlistId)
                            .stream()
                            .findFirst()
                            .orElse("");
                    List<String> songIds = new ArrayList<>();
                    sql.query(
                            "SELECT pt.syncTrackId FROM PlaylistTrack pt WHERE pt.playlistId=? AND pt.isRemoved=0"
                                    + " AND pt.scopeId='local' ORDER BY pt.`order`, pt.syncId",
                            new Object[] {playlistId},
                            stmt -> {
                                String trackId = stmt.getText(0);
                                if (trackId != null && trackId.startsWith(ID_PREFIX)) {
                                    songIds.add(trackId.substring(ID_PREFIX.length()));
                                }
                            });
                    list.add(new HostPlaylist(playlistId.substring(PLAYLIST_PREFIX.length()), title, List.copyOf(songIds)));
                }
                return list;
            }, false);
            return out == null ? List.of() : out;
        } catch (Exception e) {
            Log.w(TAG, "读取宿主歌单失败：" + HostDb.brief(e));
            return List.of();
        }
    }

    // ------------------------------------------------------------------ 自愈与维护

    /** 流服务端口变化后，把我们所有行的 path 改到新地址。 */
    public static int rewritePaths(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) return 0;
        try {
            Integer n = HostDb.onHost(sql -> {
                String prefix = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
                return sql.execUpdate(
                        "UPDATE Track SET path = ? || '/nd/' || substr(id, ?) WHERE id GLOB ?"
                                + " AND path <> ? || '/nd/' || substr(id, ?)",
                        prefix,
                        ID_PREFIX.length() + 1,
                        ID_PREFIX + "*",
                        prefix,
                        ID_PREFIX.length() + 1);
            }, true);
            return n == null ? 0 : n;
        } catch (Exception e) {
            Log.w(TAG, "改写曲目地址失败：" + HostDb.brief(e));
            return 0;
        }
    }

    /** 宿主「刷新音乐库」会把读不到标签的远程行标成不可读；这里把它们恢复回来。 */
    public static int repairReadable() {
        try {
            Integer n = HostDb.onHost(
                    sql -> sql.execUpdate("UPDATE Track SET readable=1 WHERE id GLOB ? AND readable=0", ID_PREFIX + "*"),
                    true);
            return n == null ? 0 : n;
        } catch (Exception e) {
            Log.d(TAG, "恢复可读状态失败：" + HostDb.brief(e));
            return 0;
        }
    }

    /** 我们的行里有多少被标成不可读（轮询用，便宜）。 */
    public static int countUnreadable() {
        try {
            Long n = HostDb.onHost(
                    sql -> sql.queryLong("SELECT COUNT(*) FROM Track WHERE id GLOB ? AND readable=0", ID_PREFIX + "*"),
                    false);
            return n == null ? 0 : n.intValue();
        } catch (Exception e) {
            return 0;
        }
    }

    public static int countOurs() {
        try {
            Long n = HostDb.onHost(sql -> sql.queryLong("SELECT COUNT(*) FROM Track WHERE id GLOB ?", ID_PREFIX + "*"), false);
            return n == null ? 0 : n.intValue();
        } catch (Exception e) {
            return 0;
        }
    }

    /** 我们的全部 Navidrome 歌曲 id（登记给流服务做白名单）。 */
    public static List<String> ourSongIds() {
        try {
            List<String> ids = HostDb.onHost(
                    sql -> sql.queryStrings(
                            "SELECT substr(id, ?) FROM Track WHERE id GLOB ?", ID_PREFIX.length() + 1, ID_PREFIX + "*"),
                    false);
            return ids == null ? List.of() : ids;
        } catch (Exception e) {
            Log.w(TAG, "读取曲目 id 失败：" + HostDb.brief(e));
            return List.of();
        }
    }

    /** 撤销本插件写进宿主曲库的全部内容（宿主原有行不受影响）。 */
    public static WriteResult purge() {
        if (!HostDb.available()) {
            return new WriteResult(0, 0, 0, 0, 0, 0, "宿主曲库不可写：" + HostDb.dbPath());
        }
        try {
            WriteResult result = HostDb.onHost(sql -> {
                long now = System.currentTimeMillis();
                int links = sql.execUpdate("DELETE FROM PlaylistTrack WHERE playlistId GLOB ?", PLAYLIST_PREFIX + "*");
                int playlists = sql.execUpdate("DELETE FROM Playlist WHERE id GLOB ?", PLAYLIST_PREFIX + "*");
                sql.execUpdate(
                        "DELETE FROM SyncTrack WHERE id GLOB ? AND scopeId='local' AND NOT EXISTS"
                                + " (SELECT 1 FROM PlaylistTrack pt WHERE pt.syncTrackId = SyncTrack.id)",
                        ID_PREFIX + "*");
                int tracks = sql.execUpdate("DELETE FROM Track WHERE id GLOB ?", ID_PREFIX + "*");
                sql.execUpdate(
                        "UPDATE Album SET cover='', coverModifiedTime=?, coverRevision=coverRevision+1"
                                + " WHERE cover LIKE ?",
                        now,
                        "%" + Covers.stubPrefix() + "%");
                sql.execUpdate(
                        "UPDATE Artist SET cover='', coverModifiedTime=?, coverRevision=coverRevision+1"
                                + " WHERE cover LIKE ?",
                        now,
                        "%" + Covers.stubPrefix() + "%");
                return new WriteResult(tracks, 0, 0, 0, playlists, links, null);
            }, true);
            if (result == null) {
                return new WriteResult(0, 0, 0, 0, 0, 0, "宿主连接不可用（未撤销）；请重启宿主后重试");
            }
            Log.i(TAG, "已撤销插件写入：" + result.summary());
            return result;
        } catch (Exception e) {
            Log.w(TAG, "撤销失败：" + HostDb.brief(e), e);
            return new WriteResult(0, 0, 0, 0, 0, 0, "撤销失败：" + HostDb.brief(e));
        }
    }

    // ------------------------------------------------------------------ 工具

    private static boolean hasColumn(HostDb.Sql sql, String table, String column) throws Exception {
        boolean[] found = new boolean[1];
        sql.query("PRAGMA table_info('" + table + "')", new Object[0], stmt -> {
            if (column.equals(stmt.getText(1))) found[0] = true;
        });
        return found[0];
    }

    private static String albumKey(String title, String artist) {
        return title + "\u0000" + artist;
    }

    /** RFC 4122 UUID v5（URL 命名空间），与宿主自己的 SyncId 生成方式一致。 */
    static String stable(String name) {
        try {
            UUID namespace = UUID.fromString("6ba7b811-9dad-11d1-80b4-00c04fd430c8");
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update(ByteBuffer.allocate(16)
                    .putLong(namespace.getMostSignificantBits())
                    .putLong(namespace.getLeastSignificantBits())
                    .array());
            byte[] value = digest.digest(name.getBytes(StandardCharsets.UTF_8));
            value[6] = (byte) ((value[6] & 15) | 80);
            value[8] = (byte) ((value[8] & 63) | 128);
            ByteBuffer bytes = ByteBuffer.wrap(value);
            return new UUID(bytes.getLong(), bytes.getLong()).toString();
        } catch (Exception e) {
            throw new IllegalStateException("UUID v5 不可用", e);
        }
    }
}
