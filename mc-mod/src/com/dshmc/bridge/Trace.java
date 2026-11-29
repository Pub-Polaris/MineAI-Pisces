package com.dshmc.bridge;

import com.dshmc.brain.Decide;
import com.dshmc.brain.Feature;
import com.dshmc.config.UserConfig;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.fml.loading.FMLPaths;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 策略语料记录器（schema v1，见 docs/TRACE.md）。
 *
 * 🔴 三条纪律：
 *   1. **绝不阻塞服务端 tick**：调用侧只序列化 + offer（队列满就丢并计数）；
 *   2. **IO 失败就退化**：一次 warn，然后停写（不做重试风暴、不崩）；
 *   3. **关着就零开销**：disabled 时连 JSON 都不建。
 *
 * 语料不是"日志"：日志给人看，语料给统计/切片/以后的学习用。
 */
public final class Trace {

    private static final int QUEUE_CAP = 10_000;
    private static final long FLUSH_MS = 2_000;

    private static final BlockingQueue<String> QUEUE = new ArrayBlockingQueue<>(QUEUE_CAP);
    private static final AtomicLong dropped = new AtomicLong();
    private static final AtomicLong rows = new AtomicLong();
    private static final Object WRITER_LOCK = new Object();

    private static volatile boolean forced = false;
    private static volatile boolean disabledByError = false;
    private static volatile boolean running = false;
    private static volatile Path dir = null;
    private static volatile String fileStem = "trace";
    private static volatile MinecraftServer server = null;
    private static volatile Thread writer = null;
    /** 自检临时接管时的原状态（生产 trace 的目录），跑完要还原 */
    private static volatile Path savedDir = null;
    private static volatile boolean savedForced = false;

    private Trace() {}

    /* ------------------------------------------------------------ 生命周期 --- */

    /** 服务端启动时调用；未开启则不启动 writer（但目录先算好，支持运行时开启） */
    public static void init(MinecraftServer s) {
        server = s;
        if (dir == null) {
            String level = "world";
            try {
                level = s.getWorldData().getLevelName();
            } catch (Throwable ignored) {
            }
            String safe = level.replaceAll("[^A-Za-z0-9_\\-]", "_");
            dir = FMLPaths.GAMEDIR.get().resolve("dshmc").resolve("trace").resolve(safe);
        }
        if (!enabled()) return;
        startWriter();
        Log.info("[TRACE] 语料落盘 → " + dir);
    }

    /** 运行时开关（/dshmc trace on|off） */
    public static void setEnabledRuntime(boolean on) {
        if (on) {
            disabledByError = false;
            if (dir != null) startWriter();
            Log.info("[TRACE] 运行时开启 → " + dir);
        } else {
            stopWriter(true);
            Log.info("[TRACE] 运行时关闭");
        }
    }

    public static void shutdown() {
        stopWriter(true);
        server = null;
    }

    public static boolean enabled() {
        if (disabledByError) return false;
        if (forced) return true;
        try {
            if (Boolean.parseBoolean(System.getProperty("dshmc.trace", "false"))) return true;
            UserConfig.get().load();
            return UserConfig.get().debug.trace;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 自检用：强制开启并写入指定目录（会暂存生产目录，clearForTest 时还原） */
    public static void forceForTest(Path testDir) {
        savedDir = dir;
        savedForced = forced;
        stopWriter(true);
        forced = true;
        disabledByError = false;
        dir = testDir;
        startWriter();
    }

    /**
     * 自检用：关掉临时目录。
     *
     * 🔴 必须**还原生产的 Trace**：自检和正式语料共用这个单例，以前 clearForTest 直接把
     *    writer 停掉、dir 置空 —— 于是在 MCS 上跑一次 e2e 自检，正式语料就永久停了
     *    （实测 13:12 之后 trace 再没写过一行，日志却一切正常）。
     */
    public static void clearForTest() {
        stopWriter(true);
        forced = savedForced;
        dir = savedDir;
        savedDir = null;
        savedForced = false;
        if (enabled() && dir != null) startWriter();
    }

    public static long rowsWritten() {
        return rows.get();
    }

    public static long droppedRows() {
        return dropped.get();
    }

    public static Path currentDir() {
        return dir;
    }

    /* ------------------------------------------------------------ 写入 --- */

    private static void startWriter() {
        synchronized (WRITER_LOCK) {
            if (running) return;
            running = true;
            try {
                Files.createDirectories(dir);
            } catch (Throwable t) {
                Log.warn("[TRACE] 目录创建失败，停写：" + t);
                running = false;
                disabledByError = true;
                return;
            }
            Thread t = new Thread(Trace::writerLoop, "dshmc-trace-writer");
            t.setDaemon(true);
            writer = t;
            t.start();
        }
    }

    private static void stopWriter(boolean flush) {
        synchronized (WRITER_LOCK) {
            if (!running) return;
            running = false;
            Thread t = writer;
            if (t != null) {
                t.interrupt();
                try {
                    t.join(3_000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            if (flush) drainOnce();
        }
    }

    private static void writerLoop() {
        Path f = null;
        StringBuilder batch = new StringBuilder();
        while (running) {
            try {
                String line = QUEUE.poll(250, java.util.concurrent.TimeUnit.MILLISECONDS);
                batch.setLength(0);
                int n = 0;
                if (line != null) {
                    batch.append(line).append('\n');
                    n = 1;
                    while (n < 200 && (line = QUEUE.poll()) != null) {
                        batch.append(line).append('\n');
                        n++;
                    }
                }
                if (n == 0) continue;
                if (f == null) f = nextFile();
                Files.writeString(f, batch.toString(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                rows.addAndGet(n);
            } catch (InterruptedException e) {
                break;
            } catch (Throwable t) {
                Log.warn("[TRACE] 写盘失败，停止记录：" + t);
                disabledByError = true;
                break;
            }
        }
        // 退出前把队列排空，别丢最后几条
        drainOnce();
    }

    private static void drainOnce() {
        try {
            Path f = nextFile();
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = QUEUE.poll()) != null) sb.append(line).append('\n');
            if (sb.length() > 0) {
                Files.writeString(f, sb.toString(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                rows.addAndGet(sb.toString().split("\n").length);
            }
        } catch (Throwable t) {
            disabledByError = true;
        }
    }

    private static Path nextFile() {
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        String shard = String.format("%04d%02d%02d-%02d",
                now.getYear(), now.getMonthValue(), now.getDayOfMonth(), now.getHour());
        return dir.resolve(fileStem + "-" + shard + ".jsonl");
    }

    private static void offer(JsonObject o) {
        if (!enabled() || dir == null) return;
        try {
            if (!QUEUE.offer(o.toString())) {
                dropped.incrementAndGet();
            }
        } catch (Throwable t) {
            dropped.incrementAndGet();
        }
    }

    /* ------------------------------------------------------------ 记录点 --- */

    private static JsonObject base(String k) {
        JsonObject o = new JsonObject();
        o.addProperty("k", k);
        o.addProperty("v", 1);
        o.addProperty("t", System.currentTimeMillis());
        MinecraftServer s = server;
        if (s != null) o.addProperty("tick", s.getTickCount());
        return o;
    }

    private static JsonArray pos(ServerPlayer p) {
        JsonArray a = new JsonArray();
        a.add(p.getBlockX());
        a.add(p.getBlockY());
        a.add(p.getBlockZ());
        return a;
    }

    /** 一轮决策 */
    public static void decision(ServerPlayer p, Feature f, Decide.Decision d) {
        if (!enabled() || p == null || d == null) return;
        try {
            JsonObject o = base("decision");
            o.add("pos", pos(p));
            o.addProperty("hp", p.getHealth());
            o.addProperty("food", p.getFoodData().getFoodLevel());
            o.addProperty("goal", d.goal());
            o.addProperty("reflex", d.reflex());
            o.addProperty("action", d.action() == null ? null : d.action().type());
            o.addProperty("reason", d.reason());
            o.addProperty("switched", d.switched());
            o.addProperty("basis", d.basis());
            o.addProperty("ref", d.ref());
            o.add("scores", topScores(d.scores()));
            if (f != null) o.add("feature", featureJson(f));
            offer(o);
        } catch (Throwable ignored) {
        }
    }

    /** 一轮结果（看世界变化，不看返回值） */
    public static void result(String goal, String action, boolean ok, String reason,
                              long tookMs, JsonObject delta, double moved, boolean arrived) {
        if (!enabled()) return;
        try {
            JsonObject o = base("result");
            o.addProperty("goal", goal);
            o.addProperty("action", action);
            o.addProperty("ok", ok);
            o.addProperty("reason", reason);
            o.addProperty("tookMs", tookMs);
            o.addProperty("moved", Math.round(moved * 100.0) / 100.0);
            o.addProperty("arrived", arrived);
            if (delta != null) o.add("delta", delta);
            offer(o);
        } catch (Throwable ignored) {
        }
    }

    /** 关键事件 */
    public static void event(String type, JsonObject data) {
        if (!enabled()) return;
        try {
            JsonObject o = base("event");
            o.addProperty("type", type);
            if (data != null) o.add("data", data);
            offer(o);
        } catch (Throwable ignored) {
        }
    }

    /** 心跳 */
    public static void beat(ServerPlayer p, String goal) {
        if (!enabled() || p == null) return;
        try {
            JsonObject o = base("beat");
            o.add("pos", pos(p));
            o.addProperty("hp", p.getHealth());
            o.addProperty("food", p.getFoodData().getFoodLevel());
            o.addProperty("goal", goal);
            o.addProperty("dropped", dropped.get());
            offer(o);
        } catch (Throwable ignored) {
        }
    }

    /** 便捷：位置差量 */
    public static JsonObject posDelta(ServerPlayer p, BlockPos before) {
        if (p == null || before == null) return null;
        JsonObject d = new JsonObject();
        JsonArray a = new JsonArray();
        a.add(p.getBlockX() - before.getX());
        a.add(p.getBlockY() - before.getY());
        a.add(p.getBlockZ() - before.getZ());
        d.add("pos", a);
        return d;
    }

    /** 背包差量（前后快照），只记变化项 */
    public static JsonObject invDelta(Map<String, Integer> before, Map<String, Integer> after) {
        if (before == null || after == null) return null;
        JsonObject inv = new JsonObject();
        for (Map.Entry<String, Integer> e : after.entrySet()) {
            int b = before.getOrDefault(e.getKey(), 0);
            int diff = e.getValue() - b;
            if (diff != 0) inv.addProperty(e.getKey(), diff);
        }
        for (Map.Entry<String, Integer> e : before.entrySet()) {
            if (!after.containsKey(e.getKey())) inv.addProperty(e.getKey(), -e.getValue());
        }
        if (inv.size() == 0) return null;
        JsonObject d = new JsonObject();
        d.add("inv", inv);
        return d;
    }

    /** 背包计数快照（主线程；36 格） */
    public static Map<String, Integer> invCounts(ServerPlayer p) {
        Map<String, Integer> m = new HashMap<>();
        if (p == null) return m;
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            var st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(st.getItem()).getPath();
            m.merge(id, st.getCount(), Integer::sum);
        }
        return m;
    }

    private static JsonObject topScores(Map<String, Double> scores) {
        JsonObject o = new JsonObject();
        if (scores == null) return o;
        scores.entrySet().stream()
                .filter(e -> e.getValue() != null && !e.getValue().isInfinite()
                        && !Double.isNaN(e.getValue()))
                .sorted((a, b) -> Double.compare(b.getValue(), a.getValue()))
                .limit(5)
                .forEach(e -> o.addProperty(e.getKey(),
                        Math.round(e.getValue() * 1000.0) / 1000.0));
        return o;
    }

    private static JsonObject featureJson(Feature f) {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, Object> e : f.toMap().entrySet()) {
            Object v = e.getValue();
            if (v == null) {
                o.addProperty(e.getKey(), (String) null);
            } else if (v instanceof Number n) {
                o.addProperty(e.getKey(), n);
            } else if (v instanceof Boolean b) {
                o.addProperty(e.getKey(), b);
            } else if (v instanceof Map<?, ?> m) {
                JsonObject sub = new JsonObject();
                for (Map.Entry<?, ?> me : m.entrySet()) {
                    Object mv = me.getValue();
                    String key = String.valueOf(me.getKey());
                    if (mv instanceof Number num) sub.addProperty(key, num);
                    else if (mv instanceof Boolean b) sub.addProperty(key, b);
                    else sub.addProperty(key, String.valueOf(mv));
                }
                o.add(e.getKey(), sub);
            } else {
                o.addProperty(e.getKey(), String.valueOf(v));
            }
        }
        return o;
    }
}
