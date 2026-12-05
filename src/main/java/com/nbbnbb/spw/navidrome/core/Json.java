package com.nbbnbb.spw.navidrome.core;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 有深度限制的 JSON 读取器（只解析，不执行任何服务端内容）。
 *
 * <p>实现思路参考 Mystery00/spw-navidrome-plugin 的 net/Json（MIT），按本插件需要重写。
 */
public final class Json {

    private final String text;
    private int pos;

    private Json(String text) {
        this.text = text;
    }

    public static Object parse(String text) {
        Json p = new Json(text);
        Object v = p.value(0);
        p.space();
        if (p.pos != text.length()) throw new IllegalArgumentException("Invalid JSON trailing data");
        return v;
    }

    private void space() {
        while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) pos++;
    }

    private char take() {
        if (pos >= text.length()) throw new IllegalArgumentException("Truncated JSON");
        return text.charAt(pos++);
    }

    private Object value(int depth) {
        if (depth > 64) throw new IllegalArgumentException("JSON nesting limit");
        space();
        char c = take();
        if (c == '"') return string();
        if (c == '{') {
            Map<String, Object> m = new LinkedHashMap<>();
            space();
            if (pos < text.length() && text.charAt(pos) == '}') {
                pos++;
                return m;
            }
            while (true) {
                space();
                if (take() != '"') throw new IllegalArgumentException("Invalid JSON key");
                String k = string();
                space();
                if (take() != ':') throw new IllegalArgumentException("Invalid JSON separator");
                m.put(k, value(depth + 1));
                space();
                c = take();
                if (c == '}') return m;
                if (c != ',') throw new IllegalArgumentException("Invalid JSON object");
            }
        }
        if (c == '[') {
            List<Object> list = new ArrayList<>();
            space();
            if (pos < text.length() && text.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(value(depth + 1));
                space();
                c = take();
                if (c == ']') return list;
                if (c != ',') throw new IllegalArgumentException("Invalid JSON array");
            }
        }
        int start = pos - 1;
        while (pos < text.length() && ",]} \t\r\n".indexOf(text.charAt(pos)) < 0) pos++;
        String word = text.substring(start, pos);
        return switch (word) {
            case "true" -> Boolean.TRUE;
            case "false" -> Boolean.FALSE;
            case "null" -> null;
            default -> {
                if (!word.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")) {
                    throw new IllegalArgumentException("Invalid JSON value");
                }
                yield new BigDecimal(word);
            }
        };
    }

    private String string() {
        StringBuilder b = new StringBuilder();
        while (true) {
            char c = take();
            if (c == '"') return b.toString();
            if (c < 32) throw new IllegalArgumentException("Invalid JSON control character");
            if (c == '\\') {
                c = take();
                switch (c) {
                    case '"', '\\', '/' -> b.append(c);
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'u' -> {
                        if (pos + 4 > text.length()) throw new IllegalArgumentException("Invalid JSON escape");
                        b.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                        pos += 4;
                    }
                    default -> throw new IllegalArgumentException("Invalid JSON escape");
                }
            } else {
                b.append(c);
            }
        }
    }

    // ------------------------------------------------------------------ 读取助手

    @SuppressWarnings("unchecked")
    public static Map<String, Object> obj(Object v) {
        return v instanceof Map<?, ?> ? (Map<String, Object>) v : Map.of();
    }

    @SuppressWarnings("unchecked")
    public static List<Object> list(Object v) {
        return v instanceof List<?> ? (List<Object>) v : List.of();
    }

    /** 取子对象；缺失或类型不符返回空 Map。 */
    public static Map<String, Object> child(Map<String, Object> m, String key) {
        return obj(m.get(key));
    }

    /** 取子数组；缺失或类型不符返回空 List。 */
    public static List<Object> children(Map<String, Object> m, String key) {
        return list(m.get(key));
    }

    /** 字符串；缺失返回 ""（不返回 null，简化调用方）。 */
    public static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof String s ? s : "";
    }

    /** 数值；缺失或非数值返回 0。 */
    public static long num(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof BigDecimal d) return d.longValue();
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s) {
            try {
                return new BigDecimal(s.trim()).longValue();
            } catch (RuntimeException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    public static double dbl(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof BigDecimal d) return d.doubleValue();
        if (v instanceof Number n) return n.doubleValue();
        return 0d;
    }

    public static boolean bool(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof Boolean b) return b;
        if (v instanceof BigDecimal d) return d.signum() != 0;
        return false;
    }
}
