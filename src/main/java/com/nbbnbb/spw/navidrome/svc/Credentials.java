package com.nbbnbb.spw.navidrome.svc;

import com.nbbnbb.spw.navidrome.core.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

/**
 * 账号凭据存储：整体用 Windows DPAPI（当前用户）加密后原子落盘，密码不落明文。
 *
 * <p>文件结构与加密方式参考 Mystery00/spw-navidrome-plugin 的 credentials/*（MIT）。
 * DPAPI 通过宿主自带的 JNA 调用（{@code com.sun.jna.platform.win32.Crypt32Util}），不启动外部进程。
 */
public final class Credentials {

    private static final String TAG = "creds";
    private static final int MAX_SIZE = 1_000_000;

    public record Login(String address, String username, char[] password, boolean allowHttp) {}

    private final Path directory;
    private final Path file;

    public Credentials(Path dataDir) {
        this.directory = dataDir.toAbsolutePath().normalize();
        this.file = this.directory.resolve("credentials.json");
    }

    public synchronized void save(String address, String username, char[] password, boolean allowHttp)
            throws IOException {
        if (address == null || username == null || password == null) throw new IOException("凭据不完整");
        if (password.length > 100_000 || address.length() > 100_000 || username.length() > 100_000) {
            throw new IOException("凭据过长");
        }
        byte[] plain;
        try (ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeInt(1);
            out.writeUTF(address);
            out.writeUTF(username);
            out.writeBoolean(allowHttp);
            out.writeInt(password.length);
            for (char c : password) out.writeChar(c);
            plain = buffer.toByteArray();
        }
        byte[] encrypted;
        try {
            encrypted = dpapi(plain, true);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
        String json = "{\"version\":1,\"address\":" + quote(address)
                + ",\"username\":" + quote(username)
                + ",\"allowHttp\":" + allowHttp
                + ",\"ciphertext\":\"" + Base64.getEncoder().encodeToString(encrypted) + "\"}";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_SIZE) throw new IOException("凭据文件过大");
        Files.createDirectories(directory);
        Path temp = Files.createTempFile(directory, "credentials-", ".tmp");
        try {
            Files.write(temp, bytes);
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
        Log.i(TAG, "凭据已加密保存（用户 " + username + "）");
    }

    public synchronized Optional<Login> load() throws IOException {
        if (!Files.isRegularFile(file)) return Optional.empty();
        byte[] plain = null;
        try (InputStream stream = Files.newInputStream(file)) {
            byte[] bytes = stream.readNBytes(MAX_SIZE + 1);
            if (bytes.length > MAX_SIZE) throw new IOException("凭据文件过大");
            String text = new String(bytes, StandardCharsets.UTF_8);
            Object parsed = com.nbbnbb.spw.navidrome.core.Json.parse(text);
            if (!(parsed instanceof Map<?, ?> map)) throw new IOException("凭据文件格式不符");
            Object version = map.get("version");
            if (!(version instanceof java.math.BigDecimal d) || d.intValue() != 1) {
                throw new IOException("凭据文件版本不支持");
            }
            Object cipher = map.get("ciphertext");
            if (!(cipher instanceof String s)) throw new IOException("凭据文件缺少密文");
            plain = dpapi(Base64.getDecoder().decode(s), false);
            if (plain.length > MAX_SIZE) throw new IOException("凭据载荷过大");
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(plain))) {
                if (in.readInt() != 1) throw new IOException("凭据载荷版本不支持");
                String address = in.readUTF();
                String username = in.readUTF();
                boolean allowHttp = in.readBoolean();
                int length = in.readInt();
                if (length < 0 || length > 100_000 || length * 2 != in.available()) {
                    throw new IOException("凭据载荷长度异常");
                }
                char[] password = new char[length];
                for (int i = 0; i < length; i++) password[i] = in.readChar();
                return Optional.of(new Login(address, username, password, allowHttp));
            }
        } catch (RuntimeException e) {
            throw new IOException("凭据文件损坏");
        } finally {
            if (plain != null) Arrays.fill(plain, (byte) 0);
        }
    }

    public synchronized void clear() throws IOException {
        Files.deleteIfExists(file);
        Log.i(TAG, "凭据已清除");
    }

    /** 当前用户范围的 DPAPI；非 Windows 或调用失败一律抛 IOException，不泄露底层细节。 */
    private static byte[] dpapi(byte[] input, boolean protect) throws IOException {
        String os = System.getProperty("os.name", "");
        if (!os.startsWith("Windows")) throw new IOException("仅支持 Windows DPAPI");
        try {
            Class<?> crypt = Class.forName("com.sun.jna.platform.win32.Crypt32Util");
            // 仅 CRYPTPROTECT_UI_FORBIDDEN=1；不设 LOCAL_MACHINE，保持当前用户范围
            return (byte[]) crypt.getMethod(protect ? "cryptProtectData" : "cryptUnprotectData", byte[].class, int.class)
                    .invoke(null, input, 1);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            throw new IOException("Windows DPAPI 调用失败");
        }
    }

    private static String quote(String value) {
        StringBuilder result = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            if (c == '"' || c == '\\') result.append('\\').append(c);
            else if (c < 32) result.append(String.format("\\u%04x", (int) c));
            else result.append(c);
        }
        return result.append('"').toString();
    }
}
