package com.nbbnbb.spw.navidrome.host;

import com.nbbnbb.spw.navidrome.core.Log;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 曲风归一：把 Navidrome 的原始曲风文本映射成宿主 {@code Genre(major, tag)} 行。
 *
 * <p>宿主的曲风页直接查 {@code Genre} 表，而这张表由扫描时按它自带的
 * {@code com.xuncorp.voxzen.tag.GenreCatalog}（枚举，每项有 {@code type} 大类与 {@code tags} 原始标签）
 * 归一化写入。这里在运行期读同一份目录，保证我们写进去的行与宿主自己写的一致。
 */
public final class HostGenres {

    private static final String TAG = "genre";
    private static final String CLS_CATALOG = "com.xuncorp.voxzen.tag.GenreCatalog";

    private record Entry(String name, String major, List<String> tags) {}

    private static volatile List<Entry> catalog;

    private HostGenres() {}

    /** 返回若干 {major, tag}；原始文本为空时返回空列表。 */
    public static List<String[]> map(String raw) {
        List<String[]> out = new ArrayList<>();
        if (raw == null) return out;
        String whole = raw.trim();
        if (whole.isEmpty()) return out;
        List<Entry> entries = catalog();
        for (String part : split(whole)) {
            boolean matched = false;
            for (Entry e : entries) {
                if (e.name().equalsIgnoreCase(part) || containsIgnoreCase(e.tags(), part)) {
                    out.add(new String[] {e.major(), e.name()});
                    matched = true;
                }
            }
            if (!matched) out.add(new String[] {"Others", part});
        }
        return out;
    }

    private static List<String> split(String raw) {
        List<String> parts = new ArrayList<>();
        for (String p : raw.split("[;/,|]")) {
            String t = p.trim();
            if (!t.isEmpty() && !parts.contains(t)) parts.add(t);
        }
        if (parts.isEmpty()) parts.add(raw);
        return parts;
    }

    private static boolean containsIgnoreCase(List<String> tags, String value) {
        for (String t : tags) {
            if (t != null && t.trim().equalsIgnoreCase(value)) return true;
        }
        return false;
    }

    private static List<Entry> catalog() {
        List<Entry> cached = catalog;
        if (cached != null) return cached;
        List<Entry> loaded = new ArrayList<>();
        try {
            Class<?> cls = HostDb.load(CLS_CATALOG, null);
            if (cls != null && cls.isEnum()) {
                Field typeField = findField(cls, "type");
                Field tagsField = findField(cls, "tags");
                for (Object constant : cls.getEnumConstants()) {
                    String name = ((Enum<?>) constant).name();
                    String major = name;
                    List<String> tags = List.of();
                    if (typeField != null) {
                        Object type = typeField.get(constant);
                        if (type instanceof Enum<?> e) major = e.name();
                    }
                    if (tagsField != null) {
                        Object value = tagsField.get(constant);
                        if (value instanceof List<?> list) {
                            List<String> copy = new ArrayList<>();
                            for (Object o : list) if (o != null) copy.add(String.valueOf(o));
                            tags = List.copyOf(copy);
                        }
                    }
                    loaded.add(new Entry(name, major, tags));
                }
                Log.i(TAG, "已读取宿主曲风目录：" + loaded.size() + " 项");
            } else {
                Log.w(TAG, "宿主没有 " + CLS_CATALOG + "，曲风将按 Others 兜底");
            }
        } catch (Throwable t) {
            Log.w(TAG, "读取宿主曲风目录失败：" + HostDb.brief(t));
        }
        catalog = List.copyOf(loaded);
        return catalog;
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                // 继续往父类找
            } catch (Throwable t) {
                return null;
            }
        }
        // 名字被混淆时按形状兜底：枚举字段当 major，List 字段当 tags
        for (Field f : cls.getDeclaredFields()) {
            if (f.getType().isEnum()) {
                f.setAccessible(true);
                return f;
            }
        }
        for (Field f : cls.getDeclaredFields()) {
            if (List.class.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    /** 供日志/自检：目录是否成功读取。 */
    public static boolean ready() {
        return !catalog().isEmpty();
    }

    static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }
}
