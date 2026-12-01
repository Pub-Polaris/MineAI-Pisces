package com.dshmc.brain;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * T2 探索记忆：去过哪些区块、给地方起过哪些名字。
 *
 * 为什么需要：一个没有方向感的人只能原地打转。区块记录用来判"这地方我来过"，
 * 路标用来把抽象坐标变成"家/矿洞/那片林子"。只存摘要，不存方块状态。
 *
 * 设计：
 *   · 纯 JDK：不 import Minecraft / NeoForge / Gson —— 要能进 test-brain 无 MC classpath 编译；
 *   · 区块用 long 键（cx 高 32 位 + cz 低 32 位），Set 去重；
 *   · 路标环形缓冲，最多 {@link #MAX_WAYPOINTS} 条，满了淘汰最旧；
 *   · 落盘 JSON v1，原子写（tmp + move），读坏文件不崩：改名 .bad-&lt;millis&gt; 后以空状态启动；
 *   · 单例 {@link #get()}，{@link #load(Path)} 替换内部状态（测试/重载共用）。
 */
public final class Exploration {

    /** 路标环形缓冲容量。 */
    public static final int MAX_WAYPOINTS = 16;

    /** 一条路标：坐标 + 名字 + 记录时间（ms）。 */
    public record Waypoint(int x, int z, String name, long t) {}

    private static final Exploration INSTANCE = new Exploration();
    private static final Object LOCK = new Object();

    /** 已访问区块键，按第一次访问的先后排列（LinkedHashSet 保序，便于落盘/自测确定性）。 */
    private final Set<Long> chunks = new LinkedHashSet<>();
    /** 路标，旧 -> 新。 */
    private final Deque<Waypoint> waypoints = new ArrayDeque<>();

    private Exploration() {}

    public static Exploration get() {
        return INSTANCE;
    }

    /* -------------------------------------------------------- 区块 --- */

    /** 区块坐标 -> long 键；cx/cz 各占 32 位，互不冲突（负数也能正确往返）。 */
    public static long chunkKey(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }

    /** 记一个去过的区块（重复调用无副作用）。 */
    public void noteChunk(int cx, int cz) {
        synchronized (LOCK) {
            chunks.add(chunkKey(cx, cz));
        }
    }

    public boolean isVisited(int cx, int cz) {
        synchronized (LOCK) {
            return chunks.contains(chunkKey(cx, cz));
        }
    }

    public int visitedCount() {
        synchronized (LOCK) {
            return chunks.size();
        }
    }

    /** 取前 n 个已访问区块（按访问先后）；n &lt;= 0 返回空，n 超量返回全部。 */
    public List<Long> visitedSample(int n) {
        synchronized (LOCK) {
            if (n <= 0 || chunks.isEmpty()) return List.of();
            List<Long> out = new ArrayList<>(Math.min(n, chunks.size()));
            for (Long key : chunks) {
                out.add(key);
                if (out.size() >= n) break;
            }
            return out;
        }
    }

    /* ------------------------------------------------------- 路标 --- */

    /** 记一个路标（环形，最多 {@link #MAX_WAYPOINTS} 条；名字为空白时回落 "waypoint"）。 */
    public void noteWaypoint(int x, int z, String name) {
        String n = (name == null || name.isBlank()) ? "waypoint" : name.trim();
        synchronized (LOCK) {
            waypoints.addLast(new Waypoint(x, z, n, System.currentTimeMillis()));
            while (waypoints.size() > MAX_WAYPOINTS) waypoints.removeFirst();
        }
    }

    /** 最近 n 条路标，格式 "name@x,z"，从旧到新。 */
    public List<String> recentWaypoints(int n) {
        synchronized (LOCK) {
            if (n <= 0 || waypoints.isEmpty()) return List.of();
            List<Waypoint> all = new ArrayList<>(waypoints); // deque 迭代 = 旧 -> 新
            int from = Math.max(0, all.size() - n);
            List<String> out = new ArrayList<>(all.size() - from);
            for (int k = from; k < all.size(); k++) out.add(format(all.get(k)));
            return out;
        }
    }

    private static String format(Waypoint w) {
        return w.name() + "@" + w.x() + "," + w.z();
    }

    /* --------------------------------------------------- 持久化 --- */

    /** 写入 JSON v1；任何失败都吞掉（不打断决策机）。 */
    public void save(Path file) {
        if (file == null) return;
        synchronized (LOCK) {
            try {
                Path parent = file.getParent();
                if (parent != null) Files.createDirectories(parent);
                String json = toJson();
                Path tmp = file.resolveSibling(String.valueOf(file.getFileName()) + ".tmp");
                Files.writeString(tmp, json, StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (Throwable atomicFail) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Throwable ignored) {
                // 落盘失败不抛：探索记忆是可丢的摘要
            }
        }
    }

    /**
     * 读取 JSON v1 并替换单例内部状态。
     * 文件不存在（或不是普通文件）→ 空状态；坏 JSON → 空状态并把坏文件改名 .bad-&lt;millis&gt;。
     * 不抛异常。
     */
    /** 清空探索记录（自检用：e2e --fresh 重建世界，但 explored.json 还在 gameDir 里）。 */
    public void resetForTest() {
        synchronized (LOCK) {
            chunks.clear();
            waypoints.clear();
        }
    }

    public static Exploration load(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            resetEmpty();
            return INSTANCE;
        }
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (Throwable readFail) {
            resetEmpty();
            quarantine(file);
            return INSTANCE;
        }
        try {
            Snapshot snap = parse(text);
            synchronized (LOCK) {
                INSTANCE.chunks.clear();
                INSTANCE.chunks.addAll(snap.chunks());
                INSTANCE.waypoints.clear();
                INSTANCE.waypoints.addAll(snap.waypoints());
            }
        } catch (Throwable bad) {
            resetEmpty();
            quarantine(file);
        }
        return INSTANCE;
    }

    private record Snapshot(List<Long> chunks, List<Waypoint> waypoints) {}

    private static void resetEmpty() {
        synchronized (LOCK) {
            INSTANCE.chunks.clear();
            INSTANCE.waypoints.clear();
        }
    }

    /** 坏文件改名（失败忽略，永不抛）。 */
    private static void quarantine(Path file) {
        try {
            String name = String.valueOf(file.getFileName());
            Path bad = file.resolveSibling(name + ".bad-" + System.currentTimeMillis());
            Files.move(file, bad, StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable ignored) {
            // 改名失败也不能崩
        }
    }

    private String toJson() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"v\":1,\"chunks\":[");
        boolean first = true;
        for (Long key : chunks) {
            if (!first) sb.append(',');
            first = false;
            sb.append(key.longValue());
        }
        sb.append("],\"waypoints\":[");
        first = true;
        for (Waypoint w : waypoints) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"x\":").append(w.x())
                    .append(",\"z\":").append(w.z())
                    .append(",\"name\":\"").append(escape(w.name()))
                    .append("\",\"t\":").append(w.t())
                    .append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String escape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> b.append("\\\\");
                case '"' -> b.append("\\\"");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) {
                        b.append("\\u");
                        b.append(HEX[(c >> 12) & 0xF]).append(HEX[(c >> 8) & 0xF])
                                .append(HEX[(c >> 4) & 0xF]).append(HEX[c & 0xF]);
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        return b.toString();
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /* ----------------------------------------------------- 解析 --- */

    /** 严格解析我们的 JSON v1；任何不符合都抛（由 load 统一转成空状态 + 隔离）。 */
    private static Snapshot parse(String text) {
        P p = new P(text);
        Object root = p.value();
        p.ws();
        if (p.i != p.s.length()) throw new IllegalArgumentException("trailing data");
        if (!(root instanceof Map<?, ?> m)) throw new IllegalArgumentException("root is not object");
        if (!(m.get("v") instanceof Long v) || v != 1L) {
            throw new IllegalArgumentException("unsupported version");
        }
        if (!(m.get("chunks") instanceof List<?> cl)) throw new IllegalArgumentException("chunks");
        List<Long> outChunks = new ArrayList<>(cl.size());
        for (Object o : cl) {
            if (!(o instanceof Long key)) throw new IllegalArgumentException("chunk key");
            outChunks.add(key);
        }
        if (!(m.get("waypoints") instanceof List<?> wl)) throw new IllegalArgumentException("waypoints");
        List<Waypoint> outWaypoints = new ArrayList<>(wl.size());
        for (Object o : wl) {
            if (!(o instanceof Map<?, ?> wm)) throw new IllegalArgumentException("waypoint");
            Object x = wm.get("x");
            Object z = wm.get("z");
            Object name = wm.get("name");
            Object t = wm.get("t");
            if (!(x instanceof Long xl) || !(z instanceof Long zl)
                    || !(name instanceof String ns) || !(t instanceof Long tl)) {
                throw new IllegalArgumentException("waypoint field");
            }
            if (xl < Integer.MIN_VALUE || xl > Integer.MAX_VALUE
                    || zl < Integer.MIN_VALUE || zl > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("waypoint range");
            }
            outWaypoints.add(new Waypoint(xl.intValue(), zl.intValue(), ns, tl));
        }
        if (outWaypoints.size() > MAX_WAYPOINTS) {
            outWaypoints = new ArrayList<>(
                    outWaypoints.subList(outWaypoints.size() - MAX_WAYPOINTS, outWaypoints.size()));
        }
        return new Snapshot(outChunks, outWaypoints);
    }

    /** 极简 JSON 解析器：只服务本类的 v1 结构，但会如实拒绝任何坏语法。 */
    private static final class P {
        final String s;
        int i;

        P(String s) {
            this.s = s;
        }

        void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        char peek() {
            ws();
            if (i >= s.length()) throw new IllegalArgumentException("eof");
            return s.charAt(i);
        }

        void expect(char c) {
            if (peek() != c) throw new IllegalArgumentException("expect " + c);
            i++;
        }

        Object value() {
            char c = peek();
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

        Map<String, Object> object() {
            expect('{');
            Map<String, Object> m = new LinkedHashMap<>();
            if (peek() == '}') {
                i++;
                return m;
            }
            while (true) {
                if (peek() != '"') throw new IllegalArgumentException("key");
                String k = string();
                expect(':');
                m.put(k, value());
                char c = peek();
                if (c == ',') {
                    i++;
                } else if (c == '}') {
                    i++;
                    return m;
                } else {
                    throw new IllegalArgumentException("object");
                }
            }
        }

        List<Object> array() {
            expect('[');
            List<Object> a = new ArrayList<>();
            if (peek() == ']') {
                i++;
                return a;
            }
            while (true) {
                a.add(value());
                char c = peek();
                if (c == ',') {
                    i++;
                } else if (c == ']') {
                    i++;
                    return a;
                } else {
                    throw new IllegalArgumentException("array");
                }
            }
        }

        String string() {
            expect('"');
            StringBuilder b = new StringBuilder();
            while (true) {
                if (i >= s.length()) throw new IllegalArgumentException("eof string");
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') {
                    if (c < 0x20) throw new IllegalArgumentException("control char");
                    b.append(c);
                    continue;
                }
                if (i >= s.length()) throw new IllegalArgumentException("eof escape");
                char e = s.charAt(i++);
                switch (e) {
                    case '"' -> b.append('"');
                    case '\\' -> b.append('\\');
                    case '/' -> b.append('/');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> {
                        if (i + 4 > s.length()) throw new IllegalArgumentException("bad unicode escape");
                        int code = 0;
                        for (int k = 0; k < 4; k++) {
                            int d = Character.digit(s.charAt(i + k), 16);
                            if (d < 0) throw new IllegalArgumentException("bad unicode escape");
                            code = (code << 4) | d;
                        }
                        i += 4;
                        b.append((char) code);
                    }
                    default -> throw new IllegalArgumentException("bad escape");
                }
            }
        }

        Object literal(String word, Object val) {
            if (!s.startsWith(word, i)) throw new IllegalArgumentException("literal");
            i += word.length();
            return val;
        }

        Long number() {
            int start = i;
            if (i < s.length() && (s.charAt(i) == '-' || s.charAt(i) == '+')) i++;
            boolean digits = false;
            while (i < s.length() && Character.isDigit(s.charAt(i))) {
                i++;
                digits = true;
            }
            if (!digits) throw new IllegalArgumentException("number");
            return Long.parseLong(s.substring(start, i));
        }
    }
}
