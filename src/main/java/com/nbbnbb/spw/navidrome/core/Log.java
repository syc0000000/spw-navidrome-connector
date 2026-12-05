package com.nbbnbb.spw.navidrome.core;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * 插件日志：写插件数据目录下的 logs/plugin.log，同时把非 DEBUG 行打到宿主控制台。
 *
 * <p>纪律：宿主回调线程（播放扩展点）上<b>不许</b>调用本类——写盘会拖住播放关键路径。
 * 回调里只做内存写和入队。
 */
public final class Log {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final Object LOCK = new Object();
    private static volatile Path file;
    private static volatile boolean debug = Boolean.getBoolean("spw.navidrome.debug");

    private Log() {}

    public static void init(Path dataDir) {
        try {
            Path dir = dataDir.resolve("logs");
            Files.createDirectories(dir);
            file = dir.resolve("plugin.log");
            // 单次会话最多保留 2 MB：超过就截断重写，避免长期累积
            if (Files.isRegularFile(file) && Files.size(file) > 2L * 1024 * 1024) {
                Files.write(file, new byte[0]);
            }
        } catch (Throwable ignored) {
            file = null;
        }
    }

    public static Path file() {
        return file;
    }

    public static void i(String tag, String msg) {
        write("INFO", tag, msg, null);
    }

    public static void w(String tag, String msg) {
        write("WARN", tag, msg, null);
    }

    public static void w(String tag, String msg, Throwable t) {
        write("WARN", tag, msg, t);
    }

    public static void e(String tag, String msg, Throwable t) {
        write("ERROR", tag, msg, t);
    }

    public static void d(String tag, String msg) {
        if (debug) write("DEBUG", tag, msg, null);
    }

    private static void write(String level, String tag, String msg, Throwable t) {
        String line = LocalTime.now().format(TIME) + " " + level + " [" + tag + "] " + msg;
        if (t != null) {
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            line = line + System.lineSeparator() + sw;
        }
        if (!"DEBUG".equals(level)) {
            System.out.println("[SPW Navidrome] " + line);
        }
        Path target = file;
        if (target == null) return;
        synchronized (LOCK) {
            try (var out = Files.newBufferedWriter(
                    target,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND)) {
                out.write(line);
                out.write(System.lineSeparator());
            } catch (IOException | RuntimeException ignored) {
                // 日志失败不能影响功能
            }
        }
    }
}
