package com.dshmc.brain;

import com.dshmc.bridge.Log;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.fml.loading.FMLPaths;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * K3 情境记忆（最小集）：家、死亡点、容器、资源点。
 *
 * 为什么需要：A2 的"存箱"只能扫 8 格内的容器；死了以后也不记得死在哪。
 * 一个没有记忆的人，只能靠"当场扫描"活着——这不是人。
 *
 * 设计：
 *   · 只存**摘要**（类型 + 坐标 + 时间 + 名字），不存世界状态；
 *   · 容量有上限（死亡 16 / 容器 32 / 资源 64），满了淘汰最旧；
 *   · 落盘 `<gameDir>/dshmc/memory.json`，原子写、损坏不崩；
 *   · 查询按距离；"最近的容器"不要求当前可见（可以走过去）。
 */
public final class Memory {

    private static final int MAX_DEATHS = 16;
    private static final int MAX_CONTAINERS = 32;
    private static final int MAX_RESOURCES = 64;
    private static final int MAX_SOCIAL = 32;
    private static final int MAX_SHARED = 32;
    private static final int MAX_FIELDS = 8;

    private static final Memory INSTANCE = new Memory();
    private static final Object LOCK = new Object();

    /** 一条记忆：kind = death / container / resource */
    public record Place(String kind, int x, int y, int z, long t, String name) {}

    private final List<Place> deaths = new ArrayList<>();
    private final List<Place> containers = new ArrayList<>();
    private final List<Place> resources = new ArrayList<>();
    /** 记得的田地中心（kind=field） */
    private final List<Place> fields = new ArrayList<>();
    /** 和玩家的交互记录（kind=social，name=玩家名） */
    private final List<Place> social = new ArrayList<>();
    /** 一起经历过的事（"他看见我挖到铁"这种），给陪伴用 */
    public record Shared(String name, String what, long t) {}
    private final List<Shared> shared = new ArrayList<>();
    private boolean loaded = false;
    /** 是否已经摆过露天基地（用于"被拆了要补"） */
    private boolean campBuilt = false;

    private Memory() {}

    public static Memory get() {
        return INSTANCE;
    }

    /* ------------------------------------------------------------ 路径 --- */

    private static Path dir() {
        return FMLPaths.GAMEDIR.get().resolve("dshmc");
    }

    private static Path file() {
        return dir().resolve("memory.json");
    }

    /* ---------------------------------------------------------- 读写 --- */

    public void load() {
        synchronized (LOCK) {
            if (loaded) return;
            loaded = true;
            if (!Files.exists(file())) {
                deaths.clear();
                containers.clear();
                resources.clear();
                fields.clear();
                campBuilt = false;
                return;
            }
            try {
                JsonObject o = JsonParser.parseString(Files.readString(file(), StandardCharsets.UTF_8))
                        .getAsJsonObject();
                deaths.clear();
                containers.clear();
                resources.clear();
                fields.clear();
                for (JsonElement e : arr(o, "deaths")) deaths.add(read(e.getAsJsonObject()));
                for (JsonElement e : arr(o, "containers")) containers.add(read(e.getAsJsonObject()));
                for (JsonElement e : arr(o, "resources")) resources.add(read(e.getAsJsonObject()));
                for (JsonElement e : arr(o, "fields")) fields.add(read(e.getAsJsonObject()));
                campBuilt = o.has("campBuilt") && o.get("campBuilt").getAsBoolean();
                social.clear();
                for (JsonElement e : arr(o, "social")) social.add(read(e.getAsJsonObject()));
                shared.clear();
                for (JsonElement e : arr(o, "shared")) {
                    JsonObject q = e.getAsJsonObject();
                    shared.add(new Shared(str(q, "name"), str(q, "what"), l(q, "t")));
                }
                Log.info("[MEM] 载入 death=" + deaths.size() + " container=" + containers.size()
                        + " resource=" + resources.size());
            } catch (Throwable t) {
                deaths.clear();
                containers.clear();
                resources.clear();
                try {
                    Path bad = file().resolveSibling("memory.json.bad-" + System.currentTimeMillis());
                    Files.move(file(), bad, StandardCopyOption.REPLACE_EXISTING);
                    Log.warn("[MEM] 记忆文件损坏（" + t + "），已改名 " + bad.getFileName() + " 并以空记忆启动");
                } catch (Throwable t2) {
                    Log.warn("[MEM] 记忆文件损坏且无法改名：" + t2);
                }
            }
        }
    }

    public void save() {
        synchronized (LOCK) {
            try {
                Files.createDirectories(dir());
                JsonObject o = new JsonObject();
                o.addProperty("v", 1);
                o.add("deaths", write(deaths));
                o.add("containers", write(containers));
                o.add("resources", write(resources));
                o.add("fields", write(fields));
                o.addProperty("campBuilt", campBuilt);
                o.add("social", write(social));
                JsonArray sh = new JsonArray();
                for (Shared s : shared) {
                    JsonObject q = new JsonObject();
                    q.addProperty("name", s.name());
                    q.addProperty("what", s.what());
                    q.addProperty("t", s.t());
                    sh.add(q);
                }
                o.add("shared", sh);
                Path f = file();
                Path tmp = f.resolveSibling("memory.json.tmp");
                Files.writeString(tmp, o.toString(), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (Throwable atomicFail) {
                    Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Throwable t) {
                Log.warn("[MEM] 保存失败：" + t);
            }
        }
    }

    private static JsonArray arr(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonArray() ? o.getAsJsonArray(key) : new JsonArray();
    }

    private static JsonArray write(List<Place> list) {
        JsonArray a = new JsonArray();
        for (Place p : list) {
            JsonObject o = new JsonObject();
            o.addProperty("kind", p.kind());
            o.addProperty("x", p.x());
            o.addProperty("y", p.y());
            o.addProperty("z", p.z());
            o.addProperty("t", p.t());
            o.addProperty("name", p.name());
            a.add(o);
        }
        return a;
    }

    private static Place read(JsonObject o) {
        return new Place(str(o, "kind"), i(o, "x"), i(o, "y"), i(o, "z"), l(o, "t"), str(o, "name"));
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

    /* ---------------------------------------------------------- 记录 --- */

    public boolean campBuilt() { return campBuilt; }

    public void setCampBuilt(boolean v) {
        campBuilt = v;
        save();
    }

    public void noteDeath(int x, int y, int z) {
        add(deaths, new Place("death", x, y, z, System.currentTimeMillis(), "death"), MAX_DEATHS);
    }

    public void noteContainer(BlockPos pos, String kind) {
        if (pos == null) return;
        add(containers, new Place("container", pos.getX(), pos.getY(), pos.getZ(),
                System.currentTimeMillis(), kind == null ? "container" : kind), MAX_CONTAINERS);
    }

    public void noteResource(BlockPos pos, String kind) {
        if (pos == null) return;
        add(resources, new Place("resource", pos.getX(), pos.getY(), pos.getZ(),
                System.currentTimeMillis(), kind == null ? "block" : kind), MAX_RESOURCES);
    }

    /** 记下田地的中心（3×3 的田心） */
    public void noteField(BlockPos pos) {
        if (pos == null) return;
        add(fields, new Place("field", pos.getX(), pos.getY(), pos.getZ(),
                System.currentTimeMillis(), "wheat"), MAX_FIELDS);
    }

    /** 清掉田地记忆（自检清理用） */
    public void clearFields() {
        synchronized (LOCK) {
            load();
            fields.clear();
            save();
        }
    }

    /** 最近的田地（64 格内） */
    public BlockPos nearestField(ServerPlayer p, double maxDist) {
        if (p == null) return null;
        synchronized (LOCK) {
            load();
            Place best = null;
            double bd = maxDist * maxDist;
            for (Place q : fields) {
                double d = Math.pow(q.x() - p.getX(), 2) + Math.pow(q.z() - p.getZ(), 2);
                if (d <= bd) {
                    bd = d;
                    best = q;
                }
            }
            return best == null ? null : new BlockPos(best.x(), best.y(), best.z());
        }
    }

    /** 同一位置 3 格内已有同类记忆就更新，不重复堆 */
    private void add(List<Place> list, Place p, int max) {
        synchronized (LOCK) {
            load();
            Place same = null;
            for (Place q : list) {
                if (Math.abs(q.x() - p.x()) <= 1 && Math.abs(q.y() - p.y()) <= 1
                        && Math.abs(q.z() - p.z()) <= 1
                        && String.valueOf(q.name()).equals(String.valueOf(p.name()))) {
                    same = q;
                    break;
                }
            }
            if (same != null) list.remove(same);
            list.add(p);
            while (list.size() > max) list.remove(0);
            save();
        }
    }

    /* ---------------------------------------------------------- 查询 --- */

    public List<Place> deaths() {
        synchronized (LOCK) { load(); return List.copyOf(deaths); }
    }

    public List<Place> containers() {
        synchronized (LOCK) { load(); return List.copyOf(containers); }
    }

    public List<Place> resources() {
        synchronized (LOCK) { load(); return List.copyOf(resources); }
    }

    /** 最近容器的位置（不要求当前可见；超过 maxDist 不返回） */
    public BlockPos nearestContainer(ServerPlayer p, double maxDist) {
        if (p == null) return null;
        synchronized (LOCK) {
            load();
            Place best = null;
            double bd = maxDist * maxDist;
            for (Place q : containers) {
                double d = sq(q.x() - p.getX()) + sq(q.z() - p.getZ());
                if (d <= bd) {
                    bd = d;
                    best = q;
                }
            }
            return best == null ? null : new BlockPos(best.x(), best.y(), best.z());
        }
    }

    /** 记"见到某个玩家"（陪伴第一课：久别重逢靠它） */
    public void notePlayerSeen(String name, int x, int y, int z) {
        if (name == null || name.isBlank()) return;
        synchronized (LOCK) {
            load();
            Place same = null;
            for (Place q : social) {
                if (name.equals(q.name())) {
                    same = q;
                    break;
                }
            }
            if (same != null) social.remove(same);
            social.add(new Place("social", x, y, z, System.currentTimeMillis(), name));
            while (social.size() > MAX_SOCIAL) social.remove(0);
            save();
        }
    }

    /** 上次见到某个玩家（没有返回 null） */
    public Place lastPlayerSeen(String name) {
        if (name == null) return null;
        synchronized (LOCK) {
            load();
            Place best = null;
            for (Place q : social) {
                if (!name.equals(q.name())) continue;
                if (best == null || q.t() > best.t()) best = q;
            }
            return best;
        }
    }

    /** 忘掉某个玩家的 social 记录（测试清理/隐私） */
    public void forgetPlayer(String name) {
        if (name == null) return;
        synchronized (LOCK) {
            load();
            social.removeIf(q -> name.equals(q.name()));
            shared.removeIf(q -> name.equals(q.name()));
            save();
        }
    }

    /** 记"一起经历"（他看见我挖到东西/一起坐下） */
    public void noteSharedEvent(String name, String what) {
        if (name == null || what == null) return;
        synchronized (LOCK) {
            load();
            shared.add(new Shared(name, what, System.currentTimeMillis()));
            while (shared.size() > MAX_SHARED) shared.remove(0);
            save();
        }
    }

    /** 最近一次和这个玩家"一起经历"的事 */
    public Shared lastShared(String name) {
        if (name == null) return null;
        synchronized (LOCK) {
            load();
            Shared best = null;
            for (Shared s : shared) {
                if (!name.equals(s.name())) continue;
                if (best == null || s.t() > best.t()) best = s;
            }
            return best;
        }
    }

    /** 记一张床（复用 container 列表，kind=bed） */
    public void noteBed(BlockPos pos) {
        noteContainer(pos, "bed");
    }

    /** 最近的床（记忆里，64 格内） */
    public BlockPos nearestBed(ServerPlayer p, double maxDist) {
        if (p == null) return null;
        synchronized (LOCK) {
            load();
            Place best = null;
            double bd = maxDist * maxDist;
            for (Place q : containers) {
                if (!"bed".equals(q.name())) continue;
                double d = Math.pow(q.x() - p.getX(), 2) + Math.pow(q.z() - p.getZ(), 2);
                if (d <= bd) {
                    bd = d;
                    best = q;
                }
            }
            return best == null ? null : new BlockPos(best.x(), best.y(), best.z());
        }
    }

    /** 最近一处某类资源点（用于"记得哪片有树/石头"） */
    public BlockPos nearestResource(ServerPlayer p, String kind, double maxDist) {
        if (p == null) return null;
        synchronized (LOCK) {
            load();
            Place best = null;
            double bd = maxDist * maxDist;
            for (Place q : resources) {
                if (kind != null && !kind.equals(q.name())) continue;
                double d = sq(q.x() - p.getX()) + sq(q.z() - p.getZ());
                if (d <= bd) {
                    bd = d;
                    best = q;
                }
            }
            return best == null ? null : new BlockPos(best.x(), best.y(), best.z());
        }
    }

    /** 死亡点（最近的一个） */
    public Place lastDeath() {
        synchronized (LOCK) {
            load();
            return deaths.isEmpty() ? null : deaths.get(deaths.size() - 1);
        }
    }

    public int count() {
        synchronized (LOCK) {
            load();
            return deaths.size() + containers.size() + resources.size();
        }
    }

    public void clear() {
        synchronized (LOCK) {
            deaths.clear();
            containers.clear();
            resources.clear();
            save();
        }
    }

    public void reloadForTest() {
        synchronized (LOCK) {
            loaded = false;
            load();
        }
    }

    private static double sq(double v) {
        return v * v;
    }

    /** 给指令看的一行摘要 */
    public String describe() {
        synchronized (LOCK) {
            load();
            return "death=" + deaths.size() + " container=" + containers.size()
                    + " resource=" + resources.size() + " social=" + social.size()
                    + " shared=" + shared.size();
        }
    }
}
