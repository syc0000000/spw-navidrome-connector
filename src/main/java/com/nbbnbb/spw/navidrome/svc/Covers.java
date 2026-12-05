package com.nbbnbb.spw.navidrome.svc;

import com.nbbnbb.spw.navidrome.core.Log;
import com.nbbnbb.spw.navidrome.core.Perf;
import com.nbbnbb.spw.navidrome.net.Subsonic;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 封面来源：Navidrome 原图（内存 + 磁盘缓存）与「封面桩」。
 *
 * <p><b>原图</b>（{@link #image}）供两处使用：回环服务的 {@code /cover/<songId>} 端点（宿主播放页封面自己来拉），
 * 以及行封面 Hook（把字节交给宿主自己的 Coil 管线）。
 *
 * <p><b>封面桩</b>（{@link #ensure}）：宿主的专辑/艺术家网格只认 {@code Album.cover}/{@code Artist.cover}
 * 指向的<b>本地带内嵌图的媒体文件</b>（纯图片或 http 源都不显示），所以把原图写成最小 FLAC
 * （{@code fLaC} + 合成 STREAMINFO + PICTURE，不需要音频帧），再把未转义的 {@code file:///} URI 交给曲库写入器。
 *
 * <p>字节布局参考 FUFUTPR/spw-netease-plugin 的 svc/CoverArt（MIT），已在本插件里重写。
 */
public final class Covers {

    private static final String TAG = "cover";
    public static final int SIZE = 1200;
    private static final String STUB_PREFIX = "cover-stub-";
    private static final int MAX_MEMORY_IMAGES = 96;

    private final Path stubDir;
    private final Path imgDir;
    private final Subsonic client;
    private final Map<String, String> stubCache = new ConcurrentHashMap<>();
    private final Map<String, byte[]> imageCache = new ConcurrentHashMap<>();

    public Covers(Path dataDir, Subsonic client) {
        this.stubDir = dataDir.resolve("cover").resolve("stub");
        this.imgDir = dataDir.resolve("cover").resolve("img");
        this.client = client;
    }

    /** 取某个封面 id 的原图字节（内存 → 磁盘 → 网络）；失败返回 null。 */
    public byte[] image(String coverArtId) {
        if (coverArtId == null || coverArtId.isBlank() || client == null) return null;
        long t0 = System.nanoTime();
        byte[] cached = imageCache.get(coverArtId);
        if (cached != null) {
            Perf.record("cover-image", "内存 " + coverArtId, System.nanoTime() - t0);
            return cached;
        }
        Path file = imgDir.resolve(sha256(coverArtId) + ".img");
        try {
            if (Files.isRegularFile(file)) {
                byte[] bytes = Files.readAllBytes(file);
                if (sniffMime(bytes) != null) {
                    remember(coverArtId, bytes);
                    Perf.record("cover-image", "磁盘 " + coverArtId + " " + bytes.length + "B", System.nanoTime() - t0);
                    return bytes;
                }
            }
        } catch (Throwable ignored) {
            // 读缓存失败就当没有，继续走网络
        }
        try {
            byte[] bytes = client.coverArt(coverArtId, SIZE, 3000, 6000);
            if (bytes == null || bytes.length < 64 || sniffMime(bytes) == null) return null;
            Files.createDirectories(imgDir);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, bytes);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            remember(coverArtId, bytes);
            Perf.record("cover-image", "网络 " + coverArtId + " " + bytes.length + "B", System.nanoTime() - t0);
            return bytes;
        } catch (Throwable t) {
            Log.d(TAG, "封面 " + coverArtId + " 下载失败：" + t);
            return null;
        }
    }

    private void remember(String coverArtId, byte[] bytes) {
        if (imageCache.size() >= MAX_MEMORY_IMAGES) imageCache.clear();
        imageCache.put(coverArtId, bytes);
    }

    /** 取（必要时下载并造）某个封面 id 的本地桩，返回宿主风格的 file URI；失败返回 null。 */
    public String ensure(String coverArtId) {
        if (coverArtId == null || coverArtId.isBlank() || client == null) return null;
        String cached = stubCache.get(coverArtId);
        if (cached != null && Files.isRegularFile(Path.of(uriPath(cached)))) return cached;
        byte[] image = image(coverArtId);
        if (image == null) return null;
        String mime = sniffMime(image);
        if (mime == null) return null;
        try {
            Path stub = stubDir.resolve(STUB_PREFIX + sha256(image) + ".flac");
            if (!Files.isRegularFile(stub)) {
                Files.createDirectories(stubDir);
                Path tmp = stub.resolveSibling(stub.getFileName() + ".tmp");
                Files.write(tmp, flacStub(image, mime));
                Files.move(tmp, stub, StandardCopyOption.REPLACE_EXISTING);
            }
            String uri = fileUri(stub);
            stubCache.put(coverArtId, uri);
            return uri;
        } catch (Throwable t) {
            Log.d(TAG, "封面桩写入失败（" + coverArtId + "）：" + t);
            return null;
        }
    }

    public int stubCount() {
        return stubCache.size();
    }

    /** 宿主写库用的是未转义的 file URI（空格与中文原样），这里照它的写法。 */
    public static String fileUri(Path p) {
        String s = p.toAbsolutePath().normalize().toString().replace('\\', '/');
        return s.startsWith("/") ? "file://" + s : "file:///" + s;
    }

    /** 桩文件统一前缀（撤销写入时按它清理我们挂上去的封面）。 */
    public static String stubPrefix() {
        return STUB_PREFIX;
    }

    private static String uriPath(String fileUri) {
        String s = fileUri.startsWith("file:///") ? fileUri.substring(8) : fileUri.replaceFirst("^file://", "");
        return s.isEmpty() ? fileUri : s;
    }

    public static String sniffMime(byte[] image) {
        if (image == null || image.length < 12) return null;
        if ((image[0] & 0xFF) == 0xFF && (image[1] & 0xFF) == 0xD8 && (image[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if ((image[0] & 0xFF) == 0x89 && image[1] == 'P' && image[2] == 'N' && image[3] == 'G') {
            return "image/png";
        }
        if (image[0] == 'R' && image[1] == 'I' && image[2] == 'F' && image[3] == 'F'
                && image[8] == 'W' && image[9] == 'E' && image[10] == 'B' && image[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 按封面 id 命名缓存文件（内容寻址用字节哈希，命名用 id 哈希）。 */
    private static String sha256(String text) {
        return sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------ 最小 FLAC

    /** {@code fLaC} + STREAMINFO（合成）+ PICTURE（last）。宿主只读元数据块，不解码音频。 */
    static byte[] flacStub(byte[] image, String mime) {
        byte[] streamInfo = streamInfoBlock();
        byte[] picture = pictureBlock(image, mime);
        byte[] out = new byte[4 + streamInfo.length + picture.length];
        int p = 0;
        out[p++] = 'f';
        out[p++] = 'L';
        out[p++] = 'a';
        out[p++] = 'C';
        System.arraycopy(streamInfo, 0, out, p, streamInfo.length);
        p += streamInfo.length;
        System.arraycopy(picture, 0, out, p, picture.length);
        return out;
    }

    private static byte[] streamInfoBlock() {
        byte[] body = new byte[34];
        putU16(body, 0, 4096); // minBlockSize
        putU16(body, 2, 4096); // maxBlockSize
        // minFrameSize / maxFrameSize 保持 0
        long packed = ((long) 44100 << 44) | (1L << 41) | (15L << 36); // 44.1k / 2ch / 16bit / 总样本 0
        for (int i = 0; i < 8; i++) {
            body[10 + i] = (byte) (packed >>> (56 - 8 * i));
        }
        // 其后 16 字节 MD5 保持全 0
        return block(0, body, false);
    }

    private static byte[] pictureBlock(byte[] image, String mime) {
        byte[] m = mime.getBytes(StandardCharsets.US_ASCII);
        int len = 4 + 4 + m.length + 4 + 4 * 4 + 4 + image.length;
        byte[] body = new byte[len];
        int p = 0;
        p = putU32(body, p, 3); // picture type = Cover (front)
        p = putU32(body, p, m.length);
        System.arraycopy(m, 0, body, p, m.length);
        p += m.length;
        p = putU32(body, p, 0); // description 长度
        p = putU32(body, p, 0); // width（0 = 未知，宿主不看）
        p = putU32(body, p, 0); // height
        p = putU32(body, p, 0); // color depth
        p = putU32(body, p, 0); // indexed colors
        p = putU32(body, p, image.length);
        System.arraycopy(image, 0, body, p, image.length);
        return block(6, body, true);
    }

    private static byte[] block(int type, byte[] body, boolean last) {
        byte[] out = new byte[4 + body.length];
        out[0] = (byte) ((last ? 0x80 : 0) | (type & 0x7F));
        out[1] = (byte) (body.length >>> 16);
        out[2] = (byte) (body.length >>> 8);
        out[3] = (byte) body.length;
        System.arraycopy(body, 0, out, 4, body.length);
        return out;
    }

    private static void putU16(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 8);
        b[off + 1] = (byte) v;
    }

    private static int putU32(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
        return off + 4;
    }
}
