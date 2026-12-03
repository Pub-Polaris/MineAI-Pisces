package com.dshmc.mlp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 JSON（只依赖 JDK）。
 *
 * 为什么不直接用 Gson：{@link MlpPolicy} / Body Contract 的纯 Java 单测要在
 * **没有 Minecraft classpath** 的环境下编译运行（tools/test-brain.mjs 的做法），
 * Gson 不在那条 classpath 上。model.json 只有几十 KB，自己解析足够。
 *
 * 支持标准 JSON：对象 / 数组 / 字符串 / 数字 / true / false / null。
 * 数字一律解析成 {@link Double}（和 model.json 的写法一致）。
 */
public final class Json {

    private final String s;
    private int i;

    private Json(String s) {
        this.s = s;
        this.i = 0;
    }

    /* ------------------------------- 解析入口 ------------------------------- */

    /** 解析任意 JSON 值：返回 Map / List / String / Double / Boolean / null。 */
    public static Object parse(String text) {
        if (text == null) throw new IllegalArgumentException("JSON 为 null");
        Json p = new Json(text);
        p.skipWs();
        Object v = p.value();
        p.skipWs();
        if (p.i < p.s.length()) {
            throw p.err("JSON 结尾有多余内容");
        }
        return v;
    }

    /** 解析 JSON 对象；不是对象就抛异常。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object v = parse(text);
        if (!(v instanceof Map)) throw new IllegalArgumentException("JSON 顶层不是对象");
        return (Map<String, Object>) v;
    }

    /** 解析 JSON 数组；不是数组就抛异常。 */
    @SuppressWarnings("unchecked")
    public static List<Object> parseArray(String text) {
        Object v = parse(text);
        if (!(v instanceof List)) throw new IllegalArgumentException("JSON 顶层不是数组");
        return (List<Object>) v;
    }

    /* ------------------------------- 序列化 -------------------------------- */

    public static String stringify(Object value) {
        StringBuilder sb = new StringBuilder(256);
        write(sb, value, 0);
        return sb.toString();
    }

    private static void write(StringBuilder sb, Object v, int depth) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String str) {
            writeString(sb, str);
        } else if (v instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                sb.append("null");
            } else if (d == Math.rint(d) && Math.abs(d) < 1e15) {
                sb.append((long) d);
            } else {
                sb.append(d);
            }
        } else if (v instanceof Number n) {
            sb.append(n);
        } else if (v instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                writeString(sb, String.valueOf(e.getKey()));
                sb.append(':');
                write(sb, e.getValue(), depth + 1);
            }
            sb.append('}');
        } else if (v instanceof Iterable<?> it) {
            sb.append('[');
            boolean first = true;
            for (Object o : it) {
                if (!first) sb.append(',');
                first = false;
                write(sb, o, depth + 1);
            }
            sb.append(']');
        } else if (v.getClass().isArray()) {
            sb.append('[');
            int n = java.lang.reflect.Array.getLength(v);
            for (int k = 0; k < n; k++) {
                if (k > 0) sb.append(',');
                write(sb, java.lang.reflect.Array.get(v, k), depth + 1);
            }
            sb.append(']');
        } else {
            // 其他对象退化成字符串，避免静默写出坏 JSON
            writeString(sb, String.valueOf(v));
        }
    }

    private static void writeString(StringBuilder sb, String str) {
        sb.append('"');
        for (int k = 0; k < str.length(); k++) {
            char c = str.charAt(k);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    /* ------------------------------- 便捷取值 ------------------------------- */

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Object v) {
        if (v instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return Map.of();
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asList(Object v) {
        if (v instanceof List<?> l) {
            return (List<Object>) l;
        }
        return List.of();
    }

    public static double asDouble(Object v, double def) {
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String str) {
            try {
                return Double.parseDouble(str.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    public static int asInt(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String str) {
            try {
                return (int) Double.parseDouble(str.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    public static long asLong(Object v, long def) {
        if (v instanceof Number n) return n.longValue();
        return def;
    }

    public static String asString(Object v, String def) {
        if (v instanceof String str) return str;
        if (v != null && !(v instanceof Map) && !(v instanceof List)) return String.valueOf(v);
        return def;
    }

    public static boolean asBool(Object v, boolean def) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.doubleValue() != 0;
        if (v instanceof String str) return Boolean.parseBoolean(str.trim());
        return def;
    }

    /** 把任意数值列表读成 double[]；非数字项按 0 处理。 */
    public static double[] toDoubleArray(Object v) {
        List<Object> list = asList(v);
        double[] out = new double[list.size()];
        for (int k = 0; k < out.length; k++) {
            out[k] = asDouble(list.get(k), 0.0);
        }
        return out;
    }

    /** 把任意字符串列表读成 List<String>；非字符串项用 toString。 */
    public static List<String> toStringList(Object v) {
        List<Object> list = asList(v);
        List<String> out = new ArrayList<>(list.size());
        for (Object o : list) {
            out.add(o == null ? "" : String.valueOf(o));
        }
        return out;
    }

    /* -------------------------------- 语法分析 -------------------------------- */

    private Object value() {
        if (i >= s.length()) throw err("JSON 意外结束");
        char c = s.charAt(i);
        return switch (c) {
            case '{' -> object();
            case '[' -> array();
            case '"' -> string();
            case 't' -> literal("true", Boolean.TRUE);
            case 'f' -> literal("false", Boolean.FALSE);
            case 'n' -> literal("null", null);
            default -> number();
        };
    }

    private Map<String, Object> object() {
        expect('{');
        skipWs();
        Map<String, Object> m = new LinkedHashMap<>();
        if (peek() == '}') {
            i++;
            return m;
        }
        while (true) {
            skipWs();
            if (peek() != '"') throw err("对象的键必须是字符串");
            String key = string();
            skipWs();
            expect(':');
            skipWs();
            m.put(key, value());
            skipWs();
            char c = peek();
            if (c == ',') {
                i++;
                continue;
            }
            if (c == '}') {
                i++;
                return m;
            }
            throw err("对象里期望 , 或 }");
        }
    }

    private List<Object> array() {
        expect('[');
        skipWs();
        List<Object> l = new ArrayList<>();
        if (peek() == ']') {
            i++;
            return l;
        }
        while (true) {
            skipWs();
            l.add(value());
            skipWs();
            char c = peek();
            if (c == ',') {
                i++;
                continue;
            }
            if (c == ']') {
                i++;
                return l;
            }
            throw err("数组里期望 , 或 ]");
        }
    }

    private String string() {
        expect('"');
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (i >= s.length()) throw err("字符串未闭合");
            char c = s.charAt(i++);
            if (c == '"') return sb.toString();
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (i >= s.length()) throw err("转义未完成");
            char e = s.charAt(i++);
            switch (e) {
                case '"' -> sb.append('"');
                case '\\' -> sb.append('\\');
                case '/' -> sb.append('/');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> {
                    if (i + 4 > s.length()) throw err("\\u 转义不完整");
                    String hex = s.substring(i, i + 4);
                    i += 4;
                    try {
                        sb.append((char) Integer.parseInt(hex, 16));
                    } catch (NumberFormatException ex) {
                        throw err("\\u 转义不是十六进制：" + hex);
                    }
                }
                default -> throw err("未知转义：\\" + e);
            }
        }
    }

    private Double number() {
        int start = i;
        if (peek() == '-') i++;
        while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        if (i < s.length() && s.charAt(i) == '.') {
            i++;
            while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        }
        if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
            i++;
            if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
            while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        }
        if (start == i) throw err("不是合法 JSON 值");
        try {
            return Double.parseDouble(s.substring(start, i));
        } catch (NumberFormatException ex) {
            throw err("数字格式错误：" + s.substring(start, i));
        }
    }

    private Object literal(String word, Object result) {
        if (!s.startsWith(word, i)) throw err("期望 " + word);
        i += word.length();
        return result;
    }

    private void expect(char c) {
        if (i >= s.length() || s.charAt(i) != c) {
            throw err("期望 '" + c + "'");
        }
        i++;
    }

    private char peek() {
        if (i >= s.length()) throw err("JSON 意外结束");
        return s.charAt(i);
    }

    private void skipWs() {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++;
            else break;
        }
    }

    private IllegalArgumentException err(String msg) {
        return new IllegalArgumentException(msg + "（位置 " + i + "）");
    }
}
