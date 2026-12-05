import com.nbbnbb.spw.navidrome.core.Json;
import com.nbbnbb.spw.navidrome.net.Subsonic;
import com.nbbnbb.spw.navidrome.svc.Covers;
import com.nbbnbb.spw.navidrome.svc.Lyrics;
import com.nbbnbb.spw.navidrome.svc.Model;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 协议层冒烟测试（不进插件包）：连真实 Navidrome，验证拉取、歌词与封面桩。 */
public final class SmokeNet {

    public static void main(String[] args) throws Exception {
        String address = System.getenv("ND_ADDRESS");
        String user = System.getenv("ND_USER");
        String pass = System.getenv("ND_PASS");
        if (address == null || user == null || pass == null) {
            System.out.println("需要环境变量 ND_ADDRESS / ND_USER / ND_PASS");
            return;
        }
        try (Subsonic c = new Subsonic(address, user, pass.toCharArray(), true)) {
            c.ping();
            System.out.println("ping ok, base=" + c.baseUrl());

            List<Map<String, Object>> albums = c.albumList("alphabeticalByName", 500, 0);
            System.out.println("albums=" + albums.size());
            int songs = 0;
            Model.Song first = null;
            for (Map<String, Object> header : albums) {
                Map<String, Object> album = c.album(Json.str(header, "id"));
                List<Object> list = Json.children(album, "song");
                songs += list.size();
                if (first == null && !list.isEmpty()) first = Model.song(Json.obj(list.get(0)));
            }
            System.out.println("songs=" + songs);
            if (first == null) {
                System.out.println("曲库为空");
                return;
            }
            System.out.println("sample: id=" + first.id() + " title=" + first.title() + " artist=" + first.artist()
                    + " album=" + first.album() + " albumArtist=" + first.albumArtist() + " genre=" + first.genre()
                    + " year=" + first.year() + " number=" + first.number() + " durationMs=" + first.durationMs()
                    + " size=" + first.size() + " bitrate=" + first.bitrate() + " sampleRate=" + first.sampleRate()
                    + " bitDepth=" + first.bitDepth() + " playCount=" + first.playCount()
                    + " artists=" + first.artists() + " albumArtists=" + first.albumArtists());

            Map<String, Object> lyricsList = c.lyricsBySongId(first.id());
            String lrc = lyricsList == null ? null : Lyrics.toLrc(lyricsList);
            System.out.println("lyrics=" + (lrc == null ? "none" : lrc.split("\n").length + " lines"));
            if (lrc != null) {
                String[] lines = lrc.split("\n");
                System.out.println("  first: " + lines[0]);
                System.out.println("  last : " + lines[lines.length - 1]);
            }

            Path dir = Path.of("build", "smoke");
            Files.createDirectories(dir);
            Covers covers = new Covers(dir, c);
            String uri = covers.ensure(first.coverArt());
            System.out.println("cover uri=" + uri);
            if (uri != null) {
                Path stub = Path.of(uri.substring("file:///".length()));
                byte[] bytes = Files.readAllBytes(stub);
                boolean magic = bytes.length > 4 && bytes[0] == 'f' && bytes[1] == 'L' && bytes[2] == 'a' && bytes[3] == 'C';
                System.out.println("stub bytes=" + bytes.length + " flacMagic=" + magic);
            }

            // 原始流：取前 1 KB，确认 206/200 与 Content-Type
            var conn = c.openStream(first.id(), "bytes=0-1023");
            int status = conn.getResponseCode();
            System.out.println("stream status=" + status + " type=" + conn.getContentType()
                    + " range=" + conn.getHeaderField("Content-Range"));
            c.release(conn);

            System.out.println("playlists=" + c.playlists().size());
        }
    }
}
