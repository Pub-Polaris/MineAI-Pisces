package com.dshmc.swarm;

import com.dshmc.bridge.Log;
import com.dshmc.mlp.Json;
import com.dshmc.mlp.MlpPolicy;
import com.dshmc.mlp.RawInputPolicy;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.server.ServerLifecycleHooks;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 蜂群运行时：N 个服务端假玩家（{@link SwarmPlayer}），每个 1~2 秒错峰决策。
 *
 * 对外 API（给 T4 命令/菜单用）：
 * <pre>
 *   SwarmRuntime.get().start(8)     // 生成 8 个 bot，返回是否成功启动
 *   SwarmRuntime.get().stop()       // 全部移除（幂等）
 *   SwarmRuntime.get().status()     // 一行 JSON：运行状态/模型/指标/最近快照
 *   SwarmRuntime.get().count() / isRunning() / alive()
 *   SwarmRuntime.get().tick()       // 可选：由 ServerTickEvent 每 tick 调（不调也能跑）
 *   SwarmRuntime.get().reloadPolicy() / setModelPath(Path) / setMetricsDir(Path)
 * </pre>
 *
 * 设计要点：
 *   · **不依赖 tick 事件**：每个 {@link SwarmPlayer#tick()} 自己调
 *     {@link #onPlayerTick(SwarmPlayer)}，所以只要有人调 start/stop 就能跑；
 *     tick() 只是备用入口（指标节流 + 幂等）。
 *   · 动作限频：每 bot 每 1~2 秒一次决策；攻击 650ms、使用 500ms（SwarmPlayer 内）。
 *   · 死亡复活：SwarmPlayer 自己原地复活（1.2s 后满血 + 3s 无敌 + 回出生点）。
 *   · 指标 JSONL：`<gameDir>/dshmc/swarm/swarm.jsonl` 每 5 秒一行，
 *     四类（self/global/social/diff），v1 只观察。
 *
 * 🔴 不进 MCS/testserver 的自动化测试；真实压测由 Lead 在测试服按 8→20→100 递增。
 */
public final class SwarmRuntime {

    /** 硬上限（100 bot 是目标规模；再多先压测）。 */
    public static final int MAX_BOTS = 100;

    private static final long METRICS_INTERVAL_MS = 5000;
    private static final SwarmRuntime INSTANCE = new SwarmRuntime();

    public static SwarmRuntime get() {
        return INSTANCE;
    }

    private final List<SwarmAgentBody> agents = new ArrayList<>();
    private boolean running;
    private MinecraftServer server;
    private long startedAt;
    private long lastMetricsAt;
    private long metricsLines;
    private long startCount;
    private long lastMetricsErrorAt;
    private MlpPolicy policy;
    private Path modelPath;
    private Path metricsDir;
    private String lastModelError;
    private SwarmMetrics.Snapshot lastSnapshot;

    private SwarmRuntime() {
    }

    /* ================================ 生命周期 ================================ */

    /**
     * 生成 n 个蜂群玩家。
     *
     * @return true = 至少成功生成一个；false = 已在运行 / 没有服务器 / 全部失败
     */
    public boolean start(int n) {
        MinecraftServer srv = ServerLifecycleHooks.getCurrentServer();
        if (srv == null) {
            Log.warn("[swarm] 没有运行中的服务器，无法生成蜂群");
            return false;
        }
        // T4 的 F9 界面可能在客户端线程调；Minecraft 的实体操作必须回服务端线程
        if (!srv.isSameThread()) {
            srv.execute(() -> start(n));
            return true;
        }
        return startNow(n, srv);
    }

    private synchronized boolean startNow(int n, MinecraftServer srv) {
        if (running) {
            Log.warn("[swarm] 已经在运行（" + agents.size() + " 个），先 stop()");
            return false;
        }
        int want = Math.max(1, Math.min(MAX_BOTS, n));
        if (n > MAX_BOTS) {
            Log.warn("[swarm] 请求 " + n + " 个超过上限 " + MAX_BOTS + "，按 " + MAX_BOTS + " 处理");
        }
        this.server = srv;
        this.running = true;
        this.startedAt = System.currentTimeMillis();
        this.lastMetricsAt = startedAt;
        this.metricsLines = 0;
        this.startCount++;
        this.agents.clear();
        this.lastSnapshot = null;

        reloadPolicy();

        ServerLevel level = srv.overworld();
        BlockPos spawn = level.getSharedSpawnPos();
        long t0 = System.currentTimeMillis();
        int failures = 0;
        for (int i = 0; i < want; i++) {
            String name = botName(i);
            if (srv.getPlayerList().getPlayerByName(name) != null) {
                Log.warn("[swarm] 名字已被占用，跳过：" + name);
                failures++;
                continue;
            }
            Vec3 pos = spawnPos(level, spawn, i);
            try {
                SwarmPlayer p = SwarmPlayer.spawn(srv, level, name, pos.x, pos.y, pos.z,
                        (float) ((i * 37) % 360));
                SwarmAgentBody body = new SwarmAgentBody(p, policy);
                p.setAgent(body);
                agents.add(body);
            } catch (Throwable t) {
                failures++;
                Log.warn("[swarm] 生成 " + name + " 失败：" + t);
            }
        }
        long cost = System.currentTimeMillis() - t0;
        Log.info("[swarm] 启动：请求 " + n + "，生成 " + agents.size()
                + "，失败 " + failures + "，耗时 " + cost + "ms"
                + "，策略=" + (policy == null ? "heuristic" : "mlp(" + policy.labels() + ")"));

        if (agents.isEmpty()) {
            running = false;
            server = null;
            return false;
        }
        writeMetrics(System.currentTimeMillis());
        return true;
    }

    /** 移除全部蜂群玩家（幂等）。 */
    public void stop() {
        MinecraftServer srv = server != null ? server : ServerLifecycleHooks.getCurrentServer();
        if (srv != null && !srv.isSameThread()) {
            srv.execute(this::stop);
            return;
        }
        stopNow();
    }

    private synchronized void stopNow() {
        if (!running && agents.isEmpty()) return;
        long now = System.currentTimeMillis();
        writeMetrics(now);
        int removed = 0;
        for (SwarmAgentBody a : agents) {
            try {
                a.player().despawn();
                removed++;
            } catch (Throwable t) {
                Log.warn("[swarm] 移除 " + a.name() + " 失败：" + t);
            }
        }
        agents.clear();
        running = false;
        Log.info("[swarm] 已停止：移除 " + removed + " 个，运行 "
                + Math.max(0, now - startedAt) + "ms");
    }

    /** 服务器关服时调（幂等；只清状态，玩家由服务器统一保存/断开）。 */
    public void onServerStopping() {
        if (running) stop();
    }

    /** 可选 tick 钩子：指标节流 + 幂等。不调用也能跑（每个 bot 自己 tick）。 */
    public void tick() {
        if (!running) return;
        long now = System.currentTimeMillis();
        // 被 /kill 的假玩家：死亡后有时 isRemoved=true 且不再 tick；直接重建同名 body。
        for (int i = 0; i < agents.size(); i++) {
            SwarmAgentBody a = agents.get(i);
            try {
                SwarmPlayer p = a.player();
                if (p == null) continue;
                if (p.isRemoved()) {
                    ServerLevel level = server.overworld();
                    // 报告 P0-2：不要用死亡坐标重建（会生成在墙里 → 窒息循环）。
                    var safe = SwarmPlayer.surfaceNear(level, p.getBlockX(), p.getBlockZ());
                    Vec3 pos = safe != null
                            ? new Vec3(safe.getX() + 0.5, safe.getY(), safe.getZ() + 0.5)
                            : p.position();
                    Vec3 oldHome = p.home();
                    String name = p.getGameProfile().getName();
                    // 被 /kill 的假玩家可能 isRemoved=true 但仍在 PlayerList 里；先清旧条目，避免同名重复。
                    try {
                        server.getPlayerList().remove(p);
                    } catch (Throwable ignored) {
                    }
                    var same = server.getPlayerList().getPlayerByName(name);
                    if (same != null) {
                        try {
                            server.getPlayerList().remove(same);
                        } catch (Throwable ignored) {
                        }
                    }
                    SwarmPlayer np = SwarmPlayer.spawn(server, level, name,
                            pos.x, pos.y, pos.z, p.getYRot());
                    if (oldHome != null) np.setHome(oldHome);
                    SwarmAgentBody nb = new SwarmAgentBody(np, policy);
                    np.setAgent(nb);
                    agents.set(i, nb);
                    Log.info("[swarm] " + name + " 被移除 → 重新生成");
                } else if (p.isDeadOrDying()) {
                    p.tick();
                }
            } catch (Throwable t) {
                Log.warn("[swarm] 复活/重建失败：" + t);
            }
        }
        if (now - lastMetricsAt >= METRICS_INTERVAL_MS) {
            lastMetricsAt = now;
            writeMetrics(now);
        }
    }

    /** 每个 SwarmPlayer.tick() 回调（服务端主线程）。 */
    void onPlayerTick(SwarmPlayer player) {
        if (!running) return;
        long now = System.currentTimeMillis();
        SwarmAgentBody body = player.agent();
        if (body != null) {
            body.onTick(now);
        }
        if (now - lastMetricsAt >= METRICS_INTERVAL_MS) {
            lastMetricsAt = now;
            writeMetrics(now);
        }
    }

    /* ================================ 模型 ================================ */

    /** 重新加载 model.json（路径来自 setModelPath 或默认位置），并更新现有 bot。 */
    public synchronized boolean reloadPolicy() {
        Path path = resolveModelPath();
        this.modelPath = path;
        this.lastModelError = null;
        if (path == null) {
            this.policy = null;
            for (SwarmAgentBody a : agents) a.setPolicy(null);
            return false;
        }
        try {
            MlpPolicy loaded = MlpPolicy.load(path);
            this.policy = loaded;
            for (SwarmAgentBody a : agents) a.setPolicy(loaded);
            Log.info("[swarm] 已加载模型 " + path + "：输入 " + loaded.inputDim()
                    + " 维 / 输出 " + loaded.outputDim() + " 类 " + loaded.labels()
                    + (RawInputPolicy.isControlModel(loaded) ? "（底层控制）" : "（高层动作）"));
            return true;
        } catch (Throwable t) {
            this.policy = null;
            this.lastModelError = String.valueOf(t.getMessage());
            for (SwarmAgentBody a : agents) a.setPolicy(null);
            Log.warn("[swarm] 模型加载失败，回退启发式：" + t);
            return false;
        }
    }

    /** 指定模型文件（null = 回到默认搜索）。 */
    public void setModelPath(Path path) {
        this.modelPath = path;
    }

    /** 指定指标输出目录（默认 <gameDir>/dshmc/swarm）。 */
    public void setMetricsDir(Path dir) {
        this.metricsDir = dir;
    }

    private Path resolveModelPath() {
        if (modelPath != null) return modelPath;
        String prop = System.getProperty("dshmc.model");
        if (prop != null && !prop.isBlank()) return Path.of(prop);
        Path dir = gameDir().resolve("dshmc");
        Path[] candidates = {
                dir.resolve("mlp").resolve("model.json"),
                dir.resolve("model.json"),
                dir.resolve("mlp-model.json"),
        };
        for (Path c : candidates) {
            if (Files.isRegularFile(c)) return c;
        }
        return null;
    }

    private Path gameDir() {
        try {
            return FMLPaths.GAMEDIR.get();
        } catch (Throwable t) {
            return Path.of(".");
        }
    }

    /* ================================ 指标 ================================ */

    private Map<String, Integer> resourceTotals() {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (SwarmAgentBody a : agents) {
            try {
                for (Map.Entry<String, Integer> e : a.resourceCounts().entrySet()) {
                    out.merge(e.getKey(), e.getValue(), Integer::sum);
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private void writeMetrics(long now) {
        List<SwarmMetrics.BotSample> samples = new ArrayList<>(agents.size());
        for (SwarmAgentBody a : agents) {
            try {
                samples.add(a.sample());
            } catch (Throwable t) {
                // 单个 bot 采样失败不影响整行
            }
        }
        SwarmMetrics.Snapshot snap = SwarmMetrics.compute(samples, now, resourceTotals());
        lastSnapshot = snap;
        try {
            Path file = metricsFile();
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Files.writeString(file, snap.toJson() + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            metricsLines++;
        } catch (Throwable t) {
            long nowMs = System.currentTimeMillis();
            if (nowMs - lastMetricsErrorAt > 60_000) {
                lastMetricsErrorAt = nowMs;
                Log.warn("[swarm] 指标落盘失败：" + t);
            }
        }
    }

    /** 指标文件路径（默认 <gameDir>/dshmc/swarm/swarm.jsonl）。 */
    public Path metricsFile() {
        Path dir = metricsDir != null ? metricsDir : gameDir().resolve("dshmc").resolve("swarm");
        return dir.resolve("swarm.jsonl");
    }

    /* ================================ 状态 ================================ */

    /** 一行 JSON（命令/菜单/日志用）。 */
    public String status() {
        return Json.stringify(statusMap());
    }

    public synchronized Map<String, Object> statusMap() {
        // 服务器已经停了（单机重载世界/关服）：静态状态会留在旧实例上，这里自愈
        if (server != null && !server.isRunning() && running) {
            Log.warn("[swarm] 服务器已停止，清空蜂群运行状态");
            running = false;
            agents.clear();
            lastSnapshot = null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("running", running);
        m.put("bots", agents.size());
        m.put("alive", alive());
        m.put("max", MAX_BOTS);
        m.put("starts", startCount);
        m.put("uptimeMs", running ? System.currentTimeMillis() - startedAt : 0);

        long decisions = 0;
        long failures = 0;
        long deaths = 0;
        for (SwarmAgentBody a : agents) {
            decisions += a.decisions();
            failures += a.failures();
            deaths += a.player().deaths();
        }
        m.put("decisions", decisions);
        m.put("failures", failures);
        m.put("deaths", deaths);

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("loaded", policy != null);
        model.put("enabled", MlpPolicy.isEnabled());
        model.put("path", modelPath == null ? null : modelPath.toString());
        model.put("error", lastModelError);
        if (policy != null) {
            model.put("features", policy.inputDim());
            model.put("labels", policy.labels());
            model.put("control", RawInputPolicy.isControlModel(policy));
            model.put("hidden", policy.hidden());
        }
        m.put("model", model);

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("file", metricsFile().toString());
        metrics.put("lines", metricsLines);
        m.put("metrics", metrics);

        m.put("last", lastSnapshot == null ? null : lastSnapshot.toMap());

        List<Object> list = new ArrayList<>();
        int shown = 0;
        for (SwarmAgentBody a : agents) {
            if (shown++ >= 10) break;
            try {
                list.add(a.statusMap());
            } catch (Throwable ignored) {
                // 已移除的 bot 不显示
            }
        }
        m.put("agents", list);
        m.put("agentsShown", list.size());
        return m;
    }

    /* ================================ 查询 ================================ */

    public boolean isRunning() {
        return running;
    }

    public synchronized int count() {
        return agents.size();
    }

    public synchronized int alive() {
        int n = 0;
        for (SwarmAgentBody a : agents) {
            if (!a.player().isDeadOrDying()) n++;
        }
        return n;
    }

    public synchronized List<SwarmAgentBody> agents() {
        return List.copyOf(agents);
    }

    public MlpPolicy policy() {
        return policy;
    }

    /* ================================ 生成位置 ================================ */

    private static String botName(int index) {
        // 2026-12-03 用户口径：从 000 开始；默认不再加 Swarm 前缀。
        // 需要前缀时仍可用 -Ddshmc.swarm.prefix=Swarm 覆盖。
        String prefix = System.getProperty("dshmc.swarm.prefix", "");
        return String.format("%s%03d", prefix, index);
    }

    /** 网格排布（10 列 × 10 行，2 格间距），每个位置向下找可站立的地面。 */
    private static Vec3 spawnPos(ServerLevel level, BlockPos spawn, int index) {
        int col = index % 10;
        int row = index / 10;
        int x = spawn.getX() + (col - 4) * 4;
        int z = spawn.getZ() + (row - 4) * 4;
        int y = safeY(level, x, z, spawn.getY());
        return new Vec3(x + 0.5, y, z + 0.5);
    }

    private static int safeY(ServerLevel level, int x, int z, int fallback) {
        int top = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
        int maxY = level.getMaxBuildHeight() - 2;
        int minY = level.getMinBuildHeight() + 2;
        for (int y = Math.min(top + 1, maxY); y > minY; y--) {
            if (standable(level, new BlockPos(x, y, z))) return y;
        }
        return fallback;
    }

    /** 脚/头可站、脚下是实心且不是液体。 */
    private static boolean standable(ServerLevel level, BlockPos feet) {
        try {
            BlockState f = level.getBlockState(feet);
            BlockState h = level.getBlockState(feet.above());
            BlockState b = level.getBlockState(feet.below());
            return f.getCollisionShape(level, feet).isEmpty()
                    && h.getCollisionShape(level, feet.above()).isEmpty()
                    && !b.getCollisionShape(level, feet.below()).isEmpty()
                    && f.getFluidState().isEmpty()
                    && b.getFluidState().isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 调试/命令用：当前蜂群里的所有玩家名。 */
    public synchronized List<String> names() {
        List<String> out = new ArrayList<>(agents.size());
        for (SwarmAgentBody a : agents) out.add(a.name());
        return out;
    }

    /** 调试用：某个 bot 是否还在线。 */
    public boolean isOnline(String name) {
        ServerPlayer p = server == null ? null : server.getPlayerList().getPlayerByName(name);
        return p != null;
    }
}
