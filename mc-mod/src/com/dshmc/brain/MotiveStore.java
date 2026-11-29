package com.dshmc.brain;

import com.dshmc.bridge.Log;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.neoforged.fml.loading.FMLPaths;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 动机层的持久化：`<gameDir>/dshmc/motives.json`。
 *
 * 规矩：
 *   · **损坏不崩**：读失败就把文件改名 `.bad-<ts>`，以空集启动；
 *   · **原子写**：先写 .tmp 再 move，NAS 上也不能出现半个文件；
 *   · 只在服务端主线程调用（决策机/指令/selftest）。
 *
 * 为什么动机要落盘：她关机重启后还得记得"家在哪、自己发过什么誓、执念做到哪了"——
 * 不记得这些，"人味"就只活在一个进程里。
 */
public final class MotiveStore {

    private static final int SCHEMA = 1;
    private static final MotiveStore INSTANCE = new MotiveStore();
    private static final Object LOCK = new Object();

    private final List<Motive.Anchor> anchors = new ArrayList<>();
    private final List<Motive.Code> codes = new ArrayList<>();
    private final List<Motive.Obsession> obsessions = new ArrayList<>();
    private boolean loaded = false;

    private MotiveStore() {}

    public static MotiveStore get() {
        return INSTANCE;
    }

    /* ------------------------------------------------------------ 路径 --- */

    private static Path dir() {
        return FMLPaths.GAMEDIR.get().resolve("dshmc");
    }

    private static Path file() {
        return dir().resolve("motives.json");
    }

    /* ---------------------------------------------------------- 读写 --- */

    /** 幂等加载；损坏文件改名保留，不抛异常 */
    public void load() {
        synchronized (LOCK) {
            if (loaded) return;
            loaded = true;
            Path f = file();
            if (!Files.exists(f)) {
                // 文件不在 = 空动机；必须清内存，否则 delete+reload 会把旧执念留在内存里
                anchors.clear();
                codes.clear();
                obsessions.clear();
                return;
            }
            try {
                String text = Files.readString(f, StandardCharsets.UTF_8);
                JsonObject o = JsonParser.parseString(text).getAsJsonObject();
                int v = o.has("v") ? o.get("v").getAsInt() : 0;
                if (v != SCHEMA) throw new IllegalStateException("schema v" + v + " != v" + SCHEMA);
                anchors.clear();
                for (JsonElement e : arr(o, "anchors")) anchors.add(readAnchor(e.getAsJsonObject()));
                codes.clear();
                for (JsonElement e : arr(o, "codes")) codes.add(readCode(e.getAsJsonObject()));
                obsessions.clear();
                for (JsonElement e : arr(o, "obsessions")) obsessions.add(readObsession(e.getAsJsonObject()));
                Log.info("[MOTIVE] 载入 " + anchors.size() + " anchor / "
                        + codes.size() + " code / " + obsessions.size() + " obsession");
            } catch (Throwable t) {
                anchors.clear();
                codes.clear();
                obsessions.clear();
                try {
                    Path bad = f.resolveSibling("motives.json.bad-" + System.currentTimeMillis());
                    Files.move(f, bad, StandardCopyOption.REPLACE_EXISTING);
                    Log.warn("[MOTIVE] 动机文件损坏（" + t + "），已改名 " + bad.getFileName() + " 并以空集启动");
                } catch (Throwable t2) {
                    Log.warn("[MOTIVE] 动机文件损坏且无法改名：" + t2);
                }
            }
        }
    }

    public void save() {
        synchronized (LOCK) {
            try {
                Files.createDirectories(dir());
                JsonObject o = new JsonObject();
                o.addProperty("v", SCHEMA);
                JsonArray as = new JsonArray();
                for (Motive.Anchor a : anchors) as.add(writeAnchor(a));
                JsonArray cs = new JsonArray();
                for (Motive.Code c : codes) cs.add(writeCode(c));
                JsonArray os = new JsonArray();
                for (Motive.Obsession x : obsessions) os.add(writeObsession(x));
                o.add("anchors", as);
                o.add("codes", cs);
                o.add("obsessions", os);
                Path f = file();
                Path tmp = f.resolveSibling("motives.json.tmp");
                Files.writeString(tmp, o.toString(), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (Throwable atomicFail) {
                    Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Throwable t) {
                Log.warn("[MOTIVE] 保存失败：" + t);
            }
        }
    }

    private static JsonArray arr(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonArray() ? o.getAsJsonArray(key) : new JsonArray();
    }

    private static Motive.Anchor readAnchor(JsonObject o) {
        return new Motive.Anchor(str(o, "id"), str(o, "kind"), i(o, "x"), i(o, "y"), i(o, "z"),
                str(o, "entityUuid"), str(o, "item"), l(o, "since"), l(o, "lastSeen"), l(o, "lostAt"));
    }

    private static Motive.Code readCode(JsonObject o) {
        return new Motive.Code(str(o, "id"), str(o, "kind"), str(o, "goal"), str(o, "condition"),
                str(o, "note"), l(o, "since"), i(o, "violations"), l(o, "lastViolation"));
    }

    private static Motive.Obsession readObsession(JsonObject o) {
        return new Motive.Obsession(str(o, "id"), str(o, "title"), str(o, "goal"), str(o, "metric"),
                l(o, "target"), l(o, "progress"), l(o, "adoptedAt"), l(o, "lastProgressAt"),
                bool(o, "done"));
    }

    private static JsonObject writeAnchor(Motive.Anchor a) {
        JsonObject o = new JsonObject();
        o.addProperty("id", a.id());
        o.addProperty("kind", a.kind());
        o.addProperty("x", a.x());
        o.addProperty("y", a.y());
        o.addProperty("z", a.z());
        o.addProperty("entityUuid", a.entityUuid());
        o.addProperty("item", a.item());
        o.addProperty("since", a.since());
        o.addProperty("lastSeen", a.lastSeen());
        o.addProperty("lostAt", a.lostAt());
        return o;
    }

    private static JsonObject writeCode(Motive.Code c) {
        JsonObject o = new JsonObject();
        o.addProperty("id", c.id());
        o.addProperty("kind", c.kind());
        o.addProperty("goal", c.goal());
        o.addProperty("condition", c.condition());
        o.addProperty("note", c.note());
        o.addProperty("since", c.since());
        o.addProperty("violations", c.violations());
        o.addProperty("lastViolation", c.lastViolation());
        return o;
    }

    private static JsonObject writeObsession(Motive.Obsession x) {
        JsonObject o = new JsonObject();
        o.addProperty("id", x.id());
        o.addProperty("title", x.title());
        o.addProperty("goal", x.goal());
        o.addProperty("metric", x.metric());
        o.addProperty("target", x.target());
        o.addProperty("progress", x.progress());
        o.addProperty("adoptedAt", x.adoptedAt());
        o.addProperty("lastProgressAt", x.lastProgressAt());
        o.addProperty("done", x.done());
        return o;
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : null;
    }

    private static int i(JsonObject o, String k) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsInt() : 0;
    }

    private static long l(JsonObject o, String k) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsLong() : 0;
    }

    private static boolean bool(JsonObject o, String k) {
        return o.has(k) && !o.get(k).isJsonNull() && o.get(k).getAsBoolean();
    }

    /* ---------------------------------------------------------- 查询 --- */

    public List<Motive.Anchor> anchors() {
        synchronized (LOCK) { return List.copyOf(anchors); }
    }

    public List<Motive.Code> codes() {
        synchronized (LOCK) { return List.copyOf(codes); }
    }

    public List<Motive.Obsession> obsessions() {
        synchronized (LOCK) { return List.copyOf(obsessions); }
    }

    public Motive.Anchor homeAnchor() {
        synchronized (LOCK) {
            for (Motive.Anchor a : anchors) if ("home".equals(a.kind())) return a;
            return null;
        }
    }

    public int count() {
        synchronized (LOCK) { return anchors.size() + codes.size() + obsessions.size(); }
    }

    /* ---------------------------------------------------------- 变更 --- */

    /** 设 home anchor（同一个 id 覆盖） */
    public void setHome(int x, int y, int z) {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            Motive.Anchor old = null;
            for (Motive.Anchor a : anchors) if ("home".equals(a.kind())) old = a;
            anchors.removeIf(a -> "home".equals(a.kind()));
            anchors.add(new Motive.Anchor(old == null ? newId("anchor") : old.id(), "home",
                    x, y, z, null, null, old == null ? now : old.since(), now, 0));
            save();
        }
    }

    public void addCode(String kind, String goal, String condition, String note) {
        synchronized (LOCK) {
            codes.add(new Motive.Code(newId("code"), kind, goal, condition, note,
                    System.currentTimeMillis(), 0, 0));
            save();
        }
    }

    public void addObsession(String title, String goal, String metric, long target) {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            obsessions.add(Motive.obsession(newId("obs"), title, goal, metric, target, now));
            save();
        }
    }

    /** 记录一次法典违反（以后可能用于"她违反了会难受"） */
    public void noteViolation(String codeId) {
        synchronized (LOCK) {
            for (int i = 0; i < codes.size(); i++) {
                Motive.Code c = codes.get(i);
                if (!c.id().equals(codeId)) continue;
                codes.set(i, new Motive.Code(c.id(), c.kind(), c.goal(), c.condition(), c.note(),
                        c.since(), c.violations() + 1, System.currentTimeMillis()));
            }
            save();
        }
    }

    /**
     * 用当前世界状态推进所有执念。
     *
     * @return 刚刚完成的执念（调用方负责写 trace 事件）
     */
    public List<Motive.Obsession> updateProgress(Map<String, Integer> inv, double x, double z) {
        List<Motive.Obsession> completed = new ArrayList<>();
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            for (int i = 0; i < obsessions.size(); i++) {
                Motive.Obsession o = obsessions.get(i);
                if (o.done()) continue;
                Motive.Progress pr = Motive.progress(o, new Motive.Input(20, 20, 999, false,
                        false, List.of(), List.of(), List.of(), inv, x, z));
                Motive.Obsession next = Motive.withProgress(o, pr, now);
                if (!next.equals(o)) obsessions.set(i, next);
                if (next.done()) completed.add(next);
            }
            if (!completed.isEmpty()) save();
        }
        return completed;
    }

    public void clear() {
        synchronized (LOCK) {
            anchors.clear();
            codes.clear();
            obsessions.clear();
            save();
        }
    }

    public void reloadForTest() {
        synchronized (LOCK) {
            loaded = false;
            load();
        }
    }

    private static String newId(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
