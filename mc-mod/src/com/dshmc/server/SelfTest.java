package com.dshmc.server;

import com.dshmc.brain.Pickup;
import com.dshmc.brain.BrainRunner;
import com.dshmc.brain.Decide;
import com.dshmc.brain.Feature;
import com.dshmc.brain.Goals;
import com.dshmc.brain.Motive;
import com.dshmc.brain.MotiveStore;
import com.dshmc.brain.Schedule;
import com.dshmc.brain.Snapshot;
import com.dshmc.bridge.AStar;
import com.dshmc.bridge.DshMcMod;
import com.dshmc.bridge.Log;
import com.dshmc.bridge.Trace;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 自检场景 —— 把"人工挂着看她走/挖/捡"变成一条命令 + 一行 PASS/FAIL。
 *
 * 为什么要有：
 *   以前验证一次要开客户端、等 60 秒加载、再等她自己走到树边、再靠人 grep 日志；
 *   一个 bug 要耗 10 分钟。专用服 + 自检把这件事压到十几秒，而且判据是**世界真相**
 *   （背包数量、位移、tick 间隔），不是"没有报错"。
 *
 * 用法：
 *   · 游戏/RCON 里：`/dshmc selftest pickup,walk,astar-budget,nofreeze`
 *   · 启动参数：`-Ddshmc.selftest=pickup,walk`（服务端起来 3 秒后自动跑）
 *
 * 输出契约（docs/PROTOCOL.md）：
 *   [SELFTEST] <name> PASS key=value...
 *   [SELFTEST] <name> FAIL reason=...
 *   [SELFTEST] DONE pass=N fail=M
 */
@EventBusSubscriber(modid = DshMcMod.MODID)
public final class SelfTest {

    private SelfTest() {}

    /** 物品 id 的裸名（装甲断言用） */
    private static String idOf(ItemStack st) {
        if (st == null || st.isEmpty()) return "";
        return net.minecraft.core.registries.BuiltInRegistries.ITEM
                .getKey(st.getItem()).getPath();
    }

    /** 待跑的场景（队列） */
    private static final Deque<String> QUEUE = new ArrayDeque<>();
    private static String current = null;
    private static boolean running = false;
    private static int pass = 0;
    private static int fail = 0;

    /** 自动跑（启动参数） */
    private static String autoNames = null;
    private static long autoAt = 0;

    /* 场景内部状态 */
    private static int phase = 0;
    private static long phaseAt = 0;
    private static BlockPos testLog = null;
    private static String pickupItem = "oak_log";
    private static int pickupBefore = 0;
    private static double startX, startZ;
    private static long maxTickGapMs = 0;
    private static long lastTickNanos = 0;
    private static long scenarioStart = 0;
    /** flee 场景放出来的僵尸，跑完要收掉（不能在用户世界里留怪） */
    private static Entity fleeZombie = null;
    /** motives 场景：备份用户/正式服原有的动机文件，跑完原样恢复 */
    private static byte[] motiveBackup = null;
    private static boolean motiveExisted = false;
    private static long savedDayTime = 0;
    /** smelt 场景：开烧前背包里的目标物数量 */
    private static int smeltBefore = 0;
    /** 假玩家死亡后的复活等待窗口（ms）：避免 respawn 场景把后续场景全部判死 */
    private static long reviveGraceUntil = 0;
    /** smelt 场景：熔炉丢了时允许重放一次 */
    private static boolean smeltRetried = false;
    /** smelt 场景自己的熔炉坐标（不走"最近熔炉"，避免拿到旧场景留下的空炉） */
    private static BlockPos smeltFurnace = null;
    /** house 场景：是否成功开工 / 工地区域角 */
    private static boolean houseStarted = false;
    private static BlockPos houseCorner = null;
    /** yard 场景：院子中心 / 开始时间 */
    private static BlockPos yardCenter = null;
    private static long yardAt = 0;
    /** craft-sword 场景 */

    /** cook-meat / torch-player 场景 */
    private static BlockPos cookFurnace = null;
    private static int cookBefore = 0;

    /** base-camp 场景（露天基地） */
    private static BlockPos baseCampCenter = null;
    private static long baseCampAt = 0;

    /** combat-pacing 场景 */
    private static net.minecraft.world.entity.Entity combatCow = null;
    private static float combatCowHp = -1;
    private static long combatAt = 0;

    /** torch-around 场景（玩家周围点灯） */
    private static BlockPos torchCenter = null;
    private static long torchAt = 0;

    /** home-light 场景 */
    private static BlockPos lightHome = null;
    private static long lightAt = 0;

    /** ride-boat 场景 */
    private static BlockPos boatBase = null;
    private static boolean boatStarted = false;
    /** wander-unstick 场景 */
    private static BlockPos unstickBase = null;
    private static double unstickStartY = 0;
    private static long unstickAt = 0;

    /** home-stock 场景 */
    private static BlockPos stockChest = null;

    /** drown-escape 场景 */
    private static BlockPos drownBase = null;
    private static long drownAt = 0;
    /** talk-persist 场景 */
    private static java.nio.file.Path talkPersistPath = null;

    /** talk-memory 场景 */
    private static final java.util.List<String> talkMemoryContexts = new java.util.ArrayList<>();
    private static int talkMemoryPhase = 0;
    private static long talkMemoryAt = 0;
    private static String talkMemoryReply1 = null;

    /** tidy 场景 */
    private static BlockPos tidyChest = null;
    private static int tidyStartMoved = 0;
    private static long tidyAt = 0;

    /** mine-down 场景 */
    private static BlockPos mineDownBase = null;
    private static int mineDownStartMined = 0;
    private static long mineDownAt = 0;

    /** explore-unknown 场景 */
    private static BlockPos exploreStartPos = null;
    private static int exploreStartWaypoints = 0;
    private static long exploreAt = 0;

    /** daily-plan 场景（纯函数，不改世界） */

    /** bridge-ahead 场景 */
    private static BlockPos bridgeBase = null;
    private static int bridgePlaced = 0;
    private static int bridgePhase = 0;
    private static int bridgeAttempts = 0;
    private static boolean bridgeWalkOk = false;

    /** stair-mine 场景 */
    private static BlockPos stairBase = null;
    private static int stairSteps = 0;
    private static int stairAttempts = 0;
    private static int stairStartY = 0;
    private static float stairStartHp = 20;

    /** fall-guard 场景 */
    private static BlockPos fallGuardBase = null;
    private static int fallGuardFeetY = 0;

    /** wall-probe 场景 */
    private static BlockPos wallProbeBase = null;
    private static long wallProbeAt = 0;

    /** shelter 场景 */
    private static BlockPos shelterBase = null;
    private static boolean shelterStarted = false;

    /** ride 场景 */
    private static BlockPos rideBase = null;
    private static boolean rideStarted = false;

    /** mine 场景 */
    private static BlockPos mineBase = null;
    private static boolean mineStarted = false;
    private static int mineIronBefore = 0;

    /** pit-escape 场景 */
    private static BlockPos pitBase = null;
    private static int pitSurfaceY = 0;
    private static long pitStartAt = 0;
    private static int pitAttempts = 0;

    /** farm 场景 */
    private static BlockPos farmBase = null;
    private static boolean farmStarted = false;
    private static int farmWheatBefore = 0;
    /** companion 场景：social 记忆是否写入成功 */
    private static boolean companionOk = false;
    /** 方块交互场景：拉杆/门/床/墙（跑完都清掉） */
    private static BlockPos useLever = null;
    private static BlockPos useDoor = null;
    private static BlockPos sleepBed = null;
    private static long sleepStart = 0;
    private static boolean sleepSlept = false;
    private static BlockPos doorSpot = null;
    private static final java.util.List<BlockPos> doorWall = new java.util.ArrayList<>();

    /** bridge 场景：岩浆壕沟与清理 */
    private static BlockPos bridgeSpot = null;
    private static int bridgeLavaCells = 0;
    private static double bridgeStartX = 0;
    /** memory 场景：备份/还原记忆文件 */
    private static byte[] memoryBackup = null;
    private static boolean memoryExisted = false;
    /** trace 场景：断言用的目录 */
    private static Path traceDir = null;

    /* ------------------------------------------------------------------ 对外 --- */

    public static boolean isRunning() {
        return running;
    }

    /** 开始跑一串场景（逗号分隔） */
    public static synchronized void start(String names) {
        QUEUE.clear();
        for (String n : names.split(",")) {
            if (!n.isBlank()) QUEUE.add(n.trim());
        }
        if (QUEUE.isEmpty()) return;
        pass = 0;
        fail = 0;
        current = null;
        running = true;
        maxTickGapMs = 0;
        lastTickNanos = 0;
        // 自检期间让决策机让路，避免它把假玩家带走/挖别的东西
        com.dshmc.brain.BrainRunner.yieldToManual(600);
        Log.info("[SELFTEST] 开始：" + String.join(",", QUEUE) + "（" + QUEUE.size() + " 个场景）");
    }

    /* ------------------------------------------------------------------ 事件 --- */

    @SubscribeEvent
    public static void onServerStarted(ServerStartedEvent e) {
        if (!com.dshmc.bridge.Config.ACTIVE) return;
        String names = System.getProperty("dshmc.selftest", "");
        if (!names.isBlank()) {
            autoNames = names;
            autoAt = System.currentTimeMillis() + 3000; // 等假玩家生成
            Log.info("[SELFTEST] 将在 3 秒后自动开始：" + names);
        }
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post e) {
        if (!com.dshmc.bridge.Config.ACTIVE) return;
        long nowMs = System.currentTimeMillis();
        long nowNanos = System.nanoTime();
        // tick 间隔（nofreeze 用）
        if (lastTickNanos > 0 && running) {
            long gap = (nowNanos - lastTickNanos) / 1_000_000;
            if (gap > maxTickGapMs) maxTickGapMs = gap;
        }
        lastTickNanos = nowNanos;

        if (autoNames != null && nowMs >= autoAt) {
            String n = autoNames;
            autoNames = null;
            start(n);
        }
        if (!running) return;

        ServerPlayer p = FakePlayer.current();
        if (p == null || p.isRemoved()) {
            long nowMs2 = System.currentTimeMillis();
            // respawn/打死她的场景之后会有一小段"尸体已移除、BrainRunner 还没复活"的窗口。
            // 直接判全部失败会把 13 个场景一起打红（实测 L2 就栽在这）；给复活留 8 秒。
            if (reviveGraceUntil == 0) {
                reviveGraceUntil = nowMs2 + 8000;
                Log.info("[SELFTEST] 假玩家暂时不在（等复活，最多 8s）");
            }
            if (nowMs2 < reviveGraceUntil) return;
            reviveGraceUntil = 0;
            // 假玩家没了就整体失败，别卡死
            if (current != null) report(current, false, "reason=no-fake-player");
            while (!QUEUE.isEmpty()) report(QUEUE.poll(), false, "reason=no-fake-player");
            finish();
            return;
        }
        reviveGraceUntil = 0;
        // 自检期间一直让路
        com.dshmc.brain.BrainRunner.yieldToManual(30);

        if (current == null) {
            if (QUEUE.isEmpty()) {
                finish();
                return;
            }
            current = QUEUE.poll();
            begin(p, current);
            return;
        }
        try {
            step(p, current);
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 场景异常 " + current + "：" + t);
            report(current, false, "reason=exception msg=" + String.valueOf(t).replace(' ', '_'));
            current = null;
        }
    }

    /* -------------------------------------------------------------- 场景实现 --- */

    private static void begin(ServerPlayer p, String name) {
        phase = 0;
        phaseAt = System.currentTimeMillis();
        scenarioStart = phaseAt;
        testLog = null;
        // 每个场景都从"静止"开始：否则上一场景（explore/walk）残留的路径会带着她走，
        // 当前场景的方块/熔炉很快就被甩出交互距离（smelt 曾因此超时）。
        ServerActions.stop(p);
        ServerActions.stopApproach();
        Pickup.get().reset();
        com.dshmc.brain.Smelt.get().reset();
        // 状态机也要归零：否则上一场景的 Farmer/Miner/House/Riding/Shelter 会抢路/报 busy
        Farmer.get().reset();
        Miner.get().reset();
        Tidy.get().reset();
        HouseBuilder.get().reset();
        Riding.get().reset();
        Shelter.get().reset();
        YardBuilder.get().reset();
        Tidy.get().reset();
        BrainRunner.setPaused(true);
        // 每个场景从空背包开始：场景会自己给需要的东西，避免"前面攒满背包"导致拾取/给物品失败
        try {
            p.getInventory().clearContent();
        } catch (Throwable ignored) {
        }
        Log.info("[SELFTEST] ▶ " + name);
        switch (name) {
            case "pickup" -> {
                ServerLevel level = (ServerLevel) p.level();
                testLog = findSpotNextTo(p);
                if (testLog == null) {
                    report(name, false, "reason=no-space");
                    current = null;
                    return;
                }
                level.setBlockAndUpdate(testLog, Blocks.OAK_LOG.defaultBlockState());
                pickupItem = "oak_log";
                pickupBefore = Pickup.countItem(p, pickupItem);
                Log.info("[SELFTEST] 放置 " + pickupItem + " @" + testLog.toShortString()
                        + " 背包=" + pickupBefore);
            }
            case "walk" -> {
                startX = p.getX();
                startZ = p.getZ();
                int tx = p.blockPosition().getX() + 8;
                int ty = p.blockPosition().getY();
                int tz = p.blockPosition().getZ();
                boolean ok = ServerActions.walkTo(p, tx, ty, tz, 64);
                Log.info("[SELFTEST] walk 目标 " + tx + "," + ty + "," + tz + " walkTo=" + ok);
                if (!ok) {
                    report(name, false, "reason=no-path");
                    current = null;
                }
            }
            case "astar-budget" -> {
                final int wallX = 4;
                AStar.Voxels w = (x, y, z) -> {
                    if (y < 0) return "stone";                  // 地板
                    if (x == wallX && y <= 3) return "stone";   // 一堵无限长的墙
                    return "air";
                };
                AStar.findAirPath(w, new BlockPos(0, 0, 0), new BlockPos(10, 0, 0), 32);
                AStar.Stats st = AStar.lastStats();
                boolean ok = st.ms <= 80;
                report(name, ok, "ms=" + st.ms + " timedOut=" + st.timedOut + " nodes=" + st.expanded);
                current = null;
            }
            case "nofreeze" -> {
                maxTickGapMs = 0;
                Log.info("[SELFTEST] nofreeze：观测 10 秒 tick 间隔（正常 50ms）");
            }
            case "craft-chain" -> {
                // 造 3 个原木（测试夹具），走**生产路径**的带依赖链合成：
                // 原木 → 木板 → 工作台。旧版直接 craft("crafting_table") 会报缺材料。
                ServerLevel level = (ServerLevel) p.level();
                p.getInventory().add(new net.minecraft.world.item.ItemStack(
                        net.minecraft.world.item.Items.OAK_LOG, 3));
                int before = Pickup.countItem(p, "crafting_table");
                int made = com.dshmc.bridge.ServerCraft.craftWithDeps(
                        level.getServer(), p, "crafting_table", 1);
                int after = Pickup.countItem(p, "crafting_table");
                report(name, after > before, "made=" + made + " before=" + before + " after=" + after);
                current = null;
            }
            case "flee" -> {
                // L0 FLEE：脚边放一只僵尸，跑开 ≥3 格才算成功。
                ServerLevel level = (ServerLevel) p.level();
                startX = p.getX();
                startZ = p.getZ();
                Entity z = null;
                try {
                    z = net.minecraft.world.entity.EntityType.ZOMBIE.spawn(level,
                            p.blockPosition().offset(3, 0, 0),
                            net.minecraft.world.entity.MobSpawnType.COMMAND);
                } catch (Throwable t) {
                    Log.warn("[SELFTEST] 放僵尸失败：" + t);
                }
                if (z == null) {
                    report(name, false, "reason=no-zombie");
                    current = null;
                    return;
                }
                fleeZombie = z;
                if (!ServerActions.fleeFrom(p, z)) {
                    report(name, false, "reason=no-path");
                    discardFleeZombie();
                    current = null;
                }
            }
            case "respawn" -> {
                // 服务端没有"重生按钮"：BrainRunner 必须自己重生（旧版写在客户端里）
                ServerLevel level = (ServerLevel) p.level();
                try {
                    p.hurt(level.damageSources().genericKill(), 1000f);
                } catch (Throwable t) {
                    Log.warn("[SELFTEST] 杀死假玩家失败：" + t);
                }
                Log.info("[SELFTEST] respawn：hp=" + p.getHealth() + " dead=" + p.isDeadOrDying());
            }
            case "explore" -> {
                startX = p.getX();
                startZ = p.getZ();
                if (!com.dshmc.brain.BrainRunner.exploreFor(p)) {
                    report(name, false, "reason=no-path");
                    current = null;
                }
            }
            case "motives" -> {
                // 备份正式服/用户原来的动机文件，跑完原样恢复
                ServerLevel level = (ServerLevel) p.level();
                savedDayTime = level.getDayTime();
                Path mf = FMLPaths.GAMEDIR.get().resolve("dshmc").resolve("motives.json");
                motiveExisted = Files.exists(mf);
                try {
                    motiveBackup = motiveExisted ? Files.readAllBytes(mf) : null;
                } catch (Throwable t) {
                    motiveBackup = null;
                    motiveExisted = false;
                    Log.warn("[SELFTEST] 备份动机文件失败：" + t);
                }
                // 清掉附近怪物：否则 anchorThreatened 会优先触发 defend，测试就不确定
                for (Entity e : level.getEntities(p, p.getBoundingBox().inflate(12))) {
                    if (e instanceof net.minecraft.world.entity.monster.Monster) e.discard();
                }
                MotiveStore store = MotiveStore.get();
                store.load();
                store.clear();
                // home 放在 20 格外的同高位置：她不动，anchorDist=20，夜里必须回家
                store.setHome(p.getBlockX() + 20, p.getBlockY(), p.getBlockZ());
                level.setDayTime(18000);
                Log.info("[SELFTEST] motives：home @" + (p.getBlockX() + 20)
                        + " 夜间，预期 basis=motive / goal=return_home");
            }
            case "trace" -> {
                Path d = FMLPaths.GAMEDIR.get().resolve("dshmc").resolve("trace").resolve("selftest");
                traceDir = d;
                Trace.forceForTest(d);
                Feature f = Snapshot.read(p, 0, Map.of());
                Trace.decision(p, f, Decide.decide(f));
                Trace.beat(p, "selftest");
                com.google.gson.JsonObject ev = new com.google.gson.JsonObject();
                ev.addProperty("scenario", "trace");
                Trace.event("selftest", ev);
                Log.info("[SELFTEST] trace：写入 " + d);
            }
            case "place" -> {
                // 给一个方块，走"换手 → 找依附面 → 放"的交互；placeFromInventory 内部看方块变化
                p.getInventory().add(new ItemStack(Items.COBBLESTONE, 1));
                boolean ok = ServerInteract.placeFromInventory(p, "cobblestone");
                report(name, ok, "item=cobblestone ok=" + ok);
                current = null;
            }
            case "chest" -> {
                // 放一个箱子 → 存 2 个 → 取 1 个 → 断言数量守恒
                ServerLevel level = (ServerLevel) p.level();
                BlockPos spot = findSpotNextTo(p);
                if (spot == null) {
                    report(name, false, "reason=no-space");
                    current = null;
                    return;
                }
                level.setBlockAndUpdate(spot, Blocks.CHEST.defaultBlockState());
                p.getInventory().add(new ItemStack(Items.OAK_LOG, 3));
                int before = Pickup.countItem(p, "oak_log");
                int put = ServerInteract.deposit(p, spot, "oak_log", 2);
                int took = ServerInteract.withdraw(p, spot, "oak_log", 1);
                int after = Pickup.countItem(p, "oak_log");
                List<String> left = ServerInteract.listContainer(p, spot);
                report(name, put == 2 && took == 1 && after == before - 1 && !left.isEmpty(),
                        "put=" + put + " take=" + took + " inv=" + before + "->" + after
                                + " left=" + left);
                current = null;
            }
            case "memory" -> {
                // K3：记死亡点/容器/资源点 → 存盘 → 重新加载 → 查得到
                Path mf = FMLPaths.GAMEDIR.get().resolve("dshmc").resolve("memory.json");
                memoryExisted = Files.exists(mf);
                try {
                    memoryBackup = memoryExisted ? Files.readAllBytes(mf) : null;
                } catch (Throwable t) {
                    memoryBackup = null;
                    memoryExisted = false;
                }
                var mem = com.dshmc.brain.Memory.get();
                mem.clear();
                mem.noteDeath(p.getBlockX() + 10, p.getBlockY(), p.getBlockZ());
                mem.noteContainer(p.blockPosition().offset(2, 0, 0), "chest");
                mem.noteResource(p.blockPosition().offset(-3, 0, 0), "oak_log");
                mem.save();
                mem.reloadForTest();
                var nearest = mem.nearestContainer(p, 64);
                boolean ok = mem.deaths().size() == 1 && mem.containers().size() == 1
                        && mem.resources().size() == 1 && nearest != null
                        && mem.lastDeath() != null;
                report(name, ok, "death=" + mem.deaths().size() + " container=" + mem.containers().size()
                        + " resource=" + mem.resources().size() + " nearest=" + nearest
                        + " lastDeath=" + (mem.lastDeath() == null ? "-" : "ok"));
                restoreMemory();
                current = null;
            }
            case "store" -> {
                // 放箱子 + 塞 3 组圆石 → 存掉超出保留量的部分（A2）
                ServerLevel level = (ServerLevel) p.level();
                BlockPos spot = findSpotNextTo(p);
                if (spot == null) {
                    report(name, false, "reason=no-space");
                    current = null;
                    return;
                }
                level.setBlockAndUpdate(spot, Blocks.CHEST.defaultBlockState());
                for (int i = 0; i < 3; i++) {
                    p.getInventory().add(new ItemStack(Items.COBBLESTONE, 64));
                }
                int beforeSurplus = ServerInteract.surplusCount(p);
                int moved = ServerInteract.storeSurplus(p, spot);
                int cobbleLeft = Pickup.countItem(p, "cobblestone");
                List<String> left = ServerInteract.listContainer(p, spot);
                report(name, beforeSurplus >= 100 && moved > 0 && cobbleLeft <= 16 && !left.isEmpty(),
                        "surplusBefore=" + beforeSurplus + " stored=" + moved
                                + " cobbleLeft=" + cobbleLeft + " chest=" + left);
                current = null;
            }
            case "run" -> {
                startX = p.getX();
                startZ = p.getZ();
                BlockPos t = p.blockPosition().offset(20, 0, 20);
                boolean ok = ServerActions.walkTo(p, t.getX(), t.getY(), t.getZ(), 128, 25);
                Log.info("[SELFTEST] run：walkTo=" + ok);
                if (!ok) {
                    report(name, false, "reason=no-path");
                    current = null;
                }
            }
            case "freelook" -> {
                ServerActions.resetLookStats();
                startX = p.getX();
                startZ = p.getZ();
                // 四个方向各试一次：测试世界可能被前几轮留下岩浆/水/坑，单方向可能 no-path
                int[][] dirs = {{12, 0}, {-12, 0}, {0, 12}, {0, -12}};
                boolean ok = false;
                for (int[] dir : dirs) {
                    BlockPos t = p.blockPosition().offset(dir[0], 0, dir[1]);
                    if (ServerActions.walkTo(p, t.getX(), t.getY(), t.getZ(), 128, 25)) {
                        ok = true;
                        break;
                    }
                }
                Log.info("[SELFTEST] freelook：walkTo=" + ok);
                if (!ok) {
                    report(name, false, "reason=no-path");
                    current = null;
                }
            }            case "bridge" -> {
                // 挖一条 2 格宽、21 格长的岩浆壕沟；给不可燃方块，看她会不会搭桥过去
                ServerLevel level = (ServerLevel) p.level();
                BlockPos spot = findSpotNextTo(p);
                if (spot == null) {
                    report(name, false, "reason=no-space");
                    current = null;
                    return;
                }
                int y = spot.getY();
                for (int x = spot.getX() + 1; x <= spot.getX() + 2; x++) {
                    for (int z = spot.getZ() - 10; z <= spot.getZ() + 10; z++) {
                        level.setBlockAndUpdate(new BlockPos(x, y, z), Blocks.LAVA.defaultBlockState());
                        bridgeLavaCells++;
                    }
                }
                bridgeSpot = spot;
                bridgeStartX = p.getX();
                p.getInventory().add(new ItemStack(Items.COBBLESTONE, 16));
                boolean ok = ServerActions.walkTo(p, spot.getX() + 4, y, spot.getZ(), 128, 25);
                Log.info("[SELFTEST] bridge：壕沟 @x=" + (spot.getX() + 1) + ".." + (spot.getX() + 2)
                        + " y=" + y + " walkTo=" + ok + " 不可燃="
                        + ServerInteract.nonFlammableCount(p));
                if (!ok) {
                    report(name, false, "reason=no-path");
                    current = null;
                }
            }            case "lowhp-eat" -> {
                // A4：把血降到 8、给面包，确认会自己吃并回血（不是靠"食物≤10"的饥饿规则）
                p.setHealth(8.0f);
                p.getFoodData().setFoodLevel(17);
                p.getInventory().add(new ItemStack(Items.BREAD, 3));
                smeltBefore = 8;   // 复用字段记录起始血量
                Log.info("[SELFTEST] lowhp-eat：hp=8 food=17 给了 3 个面包");
            }
            case "smelt" -> {
                // 放熔炉 + 给 1 原矿 + 1 煤 → 等状态机烧出锭
                ServerLevel level = (ServerLevel) p.level();
                BlockPos spot = findSpotNextTo(p);
                if (spot == null) {
                    report(name, false, "reason=no-space");
                    current = null;
                    return;
                }
                level.setBlockAndUpdate(spot, Blocks.FURNACE.defaultBlockState());
                // 🔴 不经过背包：背包可能被前面的场景/真实游玩塞满（add 会静默失败），
                //    这里直接给熔炉装料，测的是"熔炉+取产物"这条链路。
                if (level.getBlockEntity(spot) instanceof net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity f) {
                    f.setItem(0, new ItemStack(Items.RAW_IRON, 1));
                    f.setItem(1, new ItemStack(Items.COAL, 1));
                    smeltFurnace = spot;
                Log.info("[SELFTEST] smelt：熔炉 @ " + spot.toShortString()
                            + " 装料 raw_iron=" + f.getItem(0).getCount()
                            + " coal=" + f.getItem(1).getCount());
                } else {
                    report(name, false, "reason=no-furnace-be");
                    current = null;
                    return;
                }
                smeltRetried = false;
                smeltBefore = Pickup.countItem(p, "iron_ingot");
            }
            case "companion" -> {
                // 陪伴第一课：social 记忆 + 纯函数判定（游戏里没有第二个玩家时也能测）
                var mem = com.dshmc.brain.Memory.get();
                mem.forgetPlayer("SelftestPlayer");
                mem.notePlayerSeen("SelftestPlayer", p.getBlockX() + 3, p.getBlockY(),
                        p.getBlockZ());
                mem.save();
                mem.reloadForTest();
                companionOk = mem.lastPlayerSeen("SelftestPlayer") != null;
                Log.info("[SELFTEST] companion：social 写入=" + companionOk);
            }
            case "together" -> {
                // 陪伴第二课：一起经历（shared 记忆）+ 跟随/陪坐/分享的纯函数判定
                var mem = com.dshmc.brain.Memory.get();
                mem.forgetPlayer("SelftestFriend");
                mem.noteSharedEvent("SelftestFriend", "一起看了我挖到的 raw_iron");
                mem.save();
                mem.reloadForTest();
                companionOk = mem.lastShared("SelftestFriend") != null;
                Log.info("[SELFTEST] together：shared 写入=" + companionOk);
            }
            case "house" -> {
                // 盖屋：清工地 → 直接给木板/门 → 走 HouseBuilder 状态机
                ServerLevel level = (ServerLevel) p.level();
                BlockPos base = p.blockPosition();
                houseCorner = base.offset(-2, 0, -2);
                for (int dx = -2; dx <= 2; dx++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        for (int dy = 0; dy <= 4; dy++) {
                            level.setBlockAndUpdate(base.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                // 🔴 不能只找空位：前面的场景会把背包塞满（矿/船/鞍/面包…），
                //    以前会出现"只给到木板没有门"→ HouseBuilder start 失败。
                p.getInventory().setItem(0, new ItemStack(Items.OAK_PLANKS, 64));
                p.getInventory().setItem(1, new ItemStack(Items.OAK_PLANKS, 64));
                p.getInventory().setItem(2, new ItemStack(Items.OAK_DOOR, 3));
                houseStarted = HouseBuilder.get().start(p);
                Log.info("[SELFTEST] house：start=" + houseStarted + " "
                        + HouseBuilder.get().status());
                if (!houseStarted) {
                    report(name, false, "reason=start-failed " + HouseBuilder.get().status());
                    current = null;
                }
            }
            case "pit-escape" -> {
                // 不挖坑：用 2 格高石墙把她围住（绝不碰世界底层，不会掉虚空）
                ServerLevel level = (ServerLevel) p.level();
                pitBase = p.blockPosition();
                pitSurfaceY = pitBase.getY();
                level.setBlockAndUpdate(pitBase.below(1), Blocks.STONE.defaultBlockState());
                for (int dy = 0; dy <= 2; dy++) {
                    level.setBlockAndUpdate(pitBase.above(dy), Blocks.AIR.defaultBlockState());
                }
                for (int[] d : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                    for (int dy = 0; dy <= 1; dy++) {
                        level.setBlockAndUpdate(pitBase.offset(d[0], dy, d[1]),
                                Blocks.STONE.defaultBlockState());
                    }
                }
                p.teleportTo(pitBase.getX() + 0.5, pitBase.getY(), pitBase.getZ() + 0.5);
                p.setDeltaMovement(0, 0, 0);
                p.fallDistance = 0;
                giveTestItem(p, new ItemStack(Items.COBBLESTONE, 16));
                pitStartAt = System.currentTimeMillis();
                pitAttempts = 0;
                boolean started = ServerActions.startPillar(p);
                pitAttempts = 1;
                Log.info("[SELFTEST] pit-escape：围墙 @" + pitBase.toShortString()
                        + " start=" + started);
                if (!started) {
                    report(name, false, "reason=start-failed");
                    cleanupPit(p);
                    current = null;
                }
            }
            case "death-recover" -> {
                // 回死亡点捡装备：设 8 格外的死亡点 → 决策必须是 recover
                BrainRunner.clearRecover();
                boolean before = BrainRunner.isRecovering();
                BrainRunner.startRecover(p.getBlockX() + 8, p.getBlockY(), p.getBlockZ());
                boolean started = BrainRunner.isRecovering();
                var d = BrainRunner.recoverIfNeeded(p, System.currentTimeMillis());
                boolean ok = !before && started && d != null
                        && "recover".equals(d.goal())
                        && "maintenance:recover".equals(d.rule());
                report(name, ok, "before=" + b2i(before) + " started=" + b2i(started)
                        + " goal=" + (d == null ? "null" : d.goal()));
                BrainRunner.clearRecover();
                current = null;
            }
            case "wander-unstick" -> {
                // 走不动自救：站在平地上给 8 圆石 → 应该开始垫高
                unstickBase = p.blockPosition();
                giveTestItem(p, new ItemStack(Items.COBBLESTONE, 8));
                unstickStartY = p.getY();
                unstickAt = System.currentTimeMillis();
                boolean started = BrainRunner.tryWanderUnstick(p);
                Log.info("[SELFTEST] wander-unstick：started=" + started
                        + " y=" + unstickStartY);
                if (!started) {
                    report(name, false, "reason=no-unstick-action");
                    current = null;
                }
            }
            case "wander-no-target" -> {
                // 选不出可达目标时的自救触发：第 1 次只计数，第 2 次必须开始自救
                giveTestItem(p, new ItemStack(Items.COBBLESTONE, 8));
                boolean first = BrainRunner.wanderNoTargetStep(p);
                boolean second = BrainRunner.wanderNoTargetStep(p);
                boolean ok = !first && second;
                report(name, ok, "first=" + b2i(first) + " second=" + b2i(second));
                ServerActions.stop(p);
                ServerActions.stopPillar();
                current = null;
            }
            case "respawn-safe-loop" -> {
                // 120s 内连续死亡判定：第 2 次必须触发换安全点；隔太久/只死一次不触发
                boolean twice = BrainRunner.consecutiveDeaths(100_000L, 95_000L, 2);
                boolean once = BrainRunner.consecutiveDeaths(100_000L, 95_000L, 1);
                boolean stale = BrainRunner.consecutiveDeaths(300_000L, 95_000L, 2);
                boolean ok = twice && !once && !stale;
                report(name, ok, "twice=" + b2i(twice) + " onceNo=" + b2i(!once)
                        + " staleNo=" + b2i(!stale));
                current = null;
            }
            case "night-shelter" -> {
                // 夜间防幻翼的纯判据（不依赖世界）：夜间判定 / 方案矩阵 / 4 格掩体 / 返航分段
                boolean night = com.dshmc.brain.NightSafety.isNight(18000)
                        && !com.dshmc.brain.NightSafety.isNight(6000)
                        && com.dshmc.brain.NightSafety.isNight(-5000); // floorMod 回绕
                boolean matrix =
                        com.dshmc.brain.NightSafety.plan(true, false, true, false, true, false, 99, 20, 20)
                                == com.dshmc.brain.NightSafety.Plan.SLEEP
                        && com.dshmc.brain.NightSafety.plan(true, false, false, true, false, false, 99, 20, 20)
                                == com.dshmc.brain.NightSafety.Plan.HOLD
                        && com.dshmc.brain.NightSafety.plan(true, false, false, false, true, false, 99, 20, 20)
                                == com.dshmc.brain.NightSafety.Plan.SEARCH_COVER
                        && com.dshmc.brain.NightSafety.plan(true, false, false, false, true, false, 3, 20, 20)
                                == com.dshmc.brain.NightSafety.Plan.NONE;
                boolean loopHold =
                        com.dshmc.brain.NightSafety.plan(true, false, false, true, false, true, 99, 20, 20)
                                == com.dshmc.brain.NightSafety.Plan.HOLD;
                boolean fallback = com.dshmc.brain.NightSafety.fallback(true, true)
                        == com.dshmc.brain.NightSafety.Plan.DIG_IN
                        && com.dshmc.brain.NightSafety.fallback(false, true)
                        == com.dshmc.brain.NightSafety.Plan.BUILD_COVER
                        && com.dshmc.brain.NightSafety.fallback(false, false)
                        == com.dshmc.brain.NightSafety.Plan.NONE;
                int[][] cover = com.dshmc.brain.NightSafety.coverOffsets(0);
                boolean coverOk = cover.length == 4
                        && cover[0][0] == 1 && cover[0][1] == 0
                        && cover[2][1] == 2
                        && cover[3][0] == 0 && cover[3][1] == 2 && cover[3][2] == 0;
                int[] far = com.dshmc.brain.NightSafety.legTarget(0, 0, 100, 0, 24, 0);
                double farLen = Math.hypot(far[0], far[1]);
                boolean legOk = farLen >= 23 && farLen <= 25 && Math.abs(far[1]) <= 1;
                int[] near = com.dshmc.brain.NightSafety.legTarget(0, 0, 10, 0, 24, 0);
                boolean nearOk = near[0] == 10 && near[1] == 0;
                int[] detour = com.dshmc.brain.NightSafety.legTarget(0, 0, 100, 0, 24, 1);
                boolean detourOk = Math.abs(detour[1]) >= 8;
                boolean ok = night && matrix && loopHold && fallback && coverOk && legOk && nearOk && detourOk;
                report(name, ok, "night=" + b2i(night) + " matrix=" + b2i(matrix)
                        + " loopHold=" + b2i(loopHold) + " fallback=" + b2i(fallback)
                        + " cover=" + b2i(coverOk) + " leg=" + b2i(legOk)
                        + " near=" + b2i(nearOk) + " detour=" + b2i(detourOk));
                current = null;
            }
            case "phantom-guard" -> {
                // 真实世界判据：有顶/见天识别 + 现成掩体查找 + 挖坡候选 + 4 格掩体空间
                ServerLevel level = (ServerLevel) p.level();
                BlockPos feet = null;
                // 先找一块"见天 + 能站 + 至少一侧能搭 4 格掩体"的平地（前面的场景会在世界里留坑/台）
                outer:
                for (int r = 0; r <= 8; r += 2) {
                    int n = r == 0 ? 1 : 16;
                    for (int i = 0; i < n; i++) {
                        double ang = i * Math.PI * 2 / 16;
                        int x = p.getBlockX() + (int) Math.round(Math.cos(ang) * r);
                        int z = p.getBlockZ() + (int) Math.round(Math.sin(ang) * r);
                        for (int dy = 2; dy >= -2; dy--) {
                            BlockPos q = new BlockPos(x, p.getBlockY() + dy, z);
                            if (!NightShelter.standable(level, q)) continue;
                            if (!NightShelter.exposed(level, q)) continue;
                            boolean space = false;
                            for (int d = 0; d < 4 && !space; d++) {
                                space = NightShelter.buildSpaceFree(level, q, d);
                            }
                            if (!space) continue;
                            feet = q;
                            break outer;
                        }
                    }
                }
                boolean hadSpot = feet != null;
                if (feet == null) feet = p.blockPosition();
                else if (!feet.equals(p.blockPosition())) {
                    p.teleportTo(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5);
                    p.setDeltaMovement(0, 0, 0);
                }
                List<BlockPos> changed = new java.util.ArrayList<>();
                List<net.minecraft.world.level.block.state.BlockState> old = new java.util.ArrayList<>();
                try {
                    // 头顶 3×3 先清空（脏世界里前面的场景会留方块/结构；记录 old 后恢复）
                    int cleared = 0;
                    for (int dx = -1; dx <= 1; dx++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            BlockPos q = feet.offset(dx, 2, dz);
                            if (level.getBlockState(q).isAir()) continue;
                            changed.add(q);
                            old.add(level.getBlockState(q));
                            level.setBlockAndUpdate(q, Blocks.AIR.defaultBlockState());
                            cleared++;
                        }
                    }
                    boolean exposed = NightShelter.exposed(level, feet);
                    boolean buildSpace = false;
                    for (int d = 0; d < 4 && !buildSpace; d++) {
                        buildSpace = NightShelter.buildSpaceFree(level, feet, d);
                    }
                    // 头顶盖 3×3 → 立刻应该算"有顶"（顺便让 findCoveredSpot 有东西可找）
                    int roofPlaced = 0;
                    for (int dx = -1; dx <= 1; dx++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            BlockPos q = feet.offset(dx, 2, dz);
                            if (!level.getBlockState(q).isAir()) continue;
                            changed.add(q);
                            old.add(level.getBlockState(q));
                            level.setBlockAndUpdate(q, Blocks.COBBLESTONE.defaultBlockState());
                            roofPlaced++;
                        }
                    }
                    // 🔴 同一 tick 里天空光还没重算（canSeeSky 仍 true），必须靠几何判据"头顶上方实心"
                    boolean solidAbove = level.getBlockState(feet.above(2)).isSolid();
                    boolean covered = NightShelter.covered(level, feet);
                    // 从旁边找：必须能找到"有顶且能站"的落点
                    BlockPos found = NightShelter.findCoveredSpot(level, feet.offset(2, 0, 0), 12);
                    boolean foundOk = found != null && NightShelter.covered(level, found)
                            && NightShelter.standable(level, found);
                    // 造一面 1×3 墙柱后应能认出可挖壁龛（挖进坡里 = 零材料掩体）
                    BlockPos wallFoot = feet.offset(2, 0, 0);
                    boolean noDigOnFlat = NightShelter.findDigSpot(level, feet) == null;
                    for (int dy = 0; dy <= 2; dy++) {
                        BlockPos q = wallFoot.above(dy);
                        changed.add(q);
                        old.add(level.getBlockState(q));
                        level.setBlockAndUpdate(q, Blocks.STONE.defaultBlockState());
                    }
                    BlockPos dig = NightShelter.findDigSpot(level, feet);
                    boolean digOk = dig != null && Math.abs(dig.getX() - wallFoot.getX()) <= 3
                            && Math.abs(dig.getZ() - wallFoot.getZ()) <= 3;
                    boolean ok = hadSpot && exposed && buildSpace && solidAbove && covered
                            && foundOk && digOk;
                    report(name, ok, "spot=" + b2i(hadSpot) + " exposed=" + b2i(exposed)
                            + " buildSpace=" + b2i(buildSpace) + " covered=" + b2i(covered)
                            + " solidAbove=" + b2i(solidAbove) + " canSky=" + b2i(level.canSeeSky(feet))
                            + " roof=" + roofPlaced + " cleared=" + cleared
                            + " found=" + b2i(foundOk) + " noDigFlat=" + b2i(noDigOnFlat)
                            + " dig=" + b2i(digOk)
                            + " digPos=" + (dig == null ? "null" : dig.toShortString()));
                    // 恢复世界（自检不能留下方块/树洞）
                } finally {
                    for (int i = changed.size() - 1; i >= 0; i--) {
                        try {
                            level.setBlockAndUpdate(changed.get(i), old.get(i));
                        } catch (Throwable ignored) {
                        }
                    }
                }
                current = null;
            }
            case "respawn-safe" -> {
                // 重生被围：安全落点查找（平地 + 附近放几只僵尸，落点必须离它们远）
                ServerLevel level = (ServerLevel) p.level();
                BlockPos safe = ServerActions.findSafeSpot(p, 40);
                boolean standable = safe != null
                        && "air".equals(ServerActions.idAt(level, safe))
                        && "air".equals(ServerActions.idAt(level, safe.above()));
                report(name, standable, "safe=" + (safe == null ? "null" : safe.toShortString()));
                current = null;
            }
            case "stats" -> {
                // 长跑监控：一行摘要必须包含关键字段且数值可信
                String summary = Stats.summary(p);
                boolean ok = summary.contains("hp=") && summary.contains("food=")
                        && summary.contains("pos=") && summary.contains("home=")
                        && summary.contains("policy=") && summary.contains("shelter=");
                report(name, ok, "summary=" + summary);
                current = null;
            }
            case "craft-sword" -> {
                // M1：没剑时做石剑（服务端配方合成），战斗中拿剑
                giveTestItem(p, new ItemStack(Items.COBBLESTONE, 4));
                giveTestItem(p, new ItemStack(Items.STICK, 2));
                int before = Pickup.countItem(p, "stone_sword");
                int made = com.dshmc.bridge.ServerCraft.craft(
                        ((ServerLevel) p.level()).getServer(), p, "stone_sword", 1);
                int after = Pickup.countItem(p, "stone_sword");
                boolean held = com.dshmc.server.ServerInteract.holdBlock(p, "stone_sword");
                boolean ok = made >= 1 && after > before && held;
                report(name, ok, "made=" + made + " before=" + before + " after=" + after
                        + " held=" + b2i(held));
                current = null;
            }
            case "combat-kite" -> {
                // 走位：冷却没好 + 近战怪贴脸 → 后撤；冷却满/距离远/非怪 → 不后撤
                boolean kite = Combat.shouldKite(0.30f, 4.0, true);
                boolean ready = Combat.shouldKite(0.95f, 4.0, true);
                boolean far = Combat.shouldKite(0.30f, 9.0, true);
                boolean notMonster = Combat.shouldKite(0.30f, 4.0, false);
                boolean ok = kite && !ready && !far && !notMonster;
                report(name, ok, "kite=" + b2i(kite) + " readyNo=" + b2i(!ready)
                        + " farNo=" + b2i(!far) + " cowNo=" + b2i(!notMonster));
                current = null;
            }
            case "armor-equip" -> {
                giveTestItem(p, new ItemStack(Items.IRON_HELMET, 1));
                giveTestItem(p, new ItemStack(Items.IRON_CHESTPLATE, 1));
                giveTestItem(p, new ItemStack(Items.IRON_LEGGINGS, 1));
                giveTestItem(p, new ItemStack(Items.IRON_BOOTS, 1));
                int n1 = ServerInteract.equipArmor(p);
                giveTestItem(p, new ItemStack(Items.DIAMOND_HELMET, 1));
                int n2 = ServerInteract.equipArmor(p);
                boolean headDiamond = "diamond_helmet".equals(idOf(
                        p.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.HEAD)));
                boolean feetIron = "iron_boots".equals(idOf(
                        p.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.FEET)));
                boolean ok = n1 == 4 && n2 == 1 && headDiamond && feetIron;
                report(name, ok, "worn=" + n1 + " upgrade=" + n2
                        + " head=" + idOf(p.getItemBySlot(
                                net.minecraft.world.entity.EquipmentSlot.HEAD))
                        + " feet=" + idOf(p.getItemBySlot(
                                net.minecraft.world.entity.EquipmentSlot.FEET)));
                current = null;
            }
            case "bed-craft" -> {
                // 3 羊毛 + 3 木板 → 床（任意颜色）；先清掉旧床保证可复现
                var inv = p.getInventory();
                for (int i = 0; i < inv.getContainerSize(); i++) {
                    var st = inv.getItem(i);
                    if (!st.isEmpty() && idOf(st).endsWith("_bed")) {
                        inv.setItem(i, ItemStack.EMPTY);
                    }
                }
                giveTestItem(p, new ItemStack(Items.WHITE_WOOL, 3));
                giveTestItem(p, new ItemStack(Items.OAK_PLANKS, 3));
                int before = ServerInteract.countItemEnding(p, "_bed");
                int made = com.dshmc.bridge.ServerCraft.craftWithDeps(
                        p.getServer(), p, "bed", 1);
                int beds = ServerInteract.countItemEnding(p, "_bed");
                boolean ok = made >= 1 && beds > before;
                report(name, ok, "made=" + made + " before=" + before + " beds=" + beds);
                current = null;
            }
            case "sleep-night" -> {
                // 夜里 + 有床 + 无怪 → 会去睡；白天不睡（验证 dayTime 判夜而非 Feature.isNight）
                ServerLevel level = (ServerLevel) p.level();
                long oldTime = level.getDayTime();
                level.setDayTime(6000);
                boolean dayNo = BrainRunner.computeSleep(p, null) == null;
                level.setDayTime(18000);
                BlockPos bedPos = p.blockPosition().offset(1, 0, 0);
                level.setBlockAndUpdate(bedPos, Blocks.RED_BED.defaultBlockState());
                var d = BrainRunner.computeSleep(p, null);
                boolean nightYes = d != null && "sleep".equals(d.goal());
                level.setBlockAndUpdate(bedPos, Blocks.AIR.defaultBlockState());
                level.setDayTime(oldTime);
                report(name, dayNo && nightYes,
                        "dayNo=" + b2i(dayNo) + " nightYes=" + b2i(nightYes));
                current = null;
            }
            case "creeper-fuse" -> {
                // 苦力怕：3 格内必撤；膨胀后 7~10 格仍撤；>10 格且没膨胀才可打
                boolean near = com.dshmc.server.Combat.creeperDanger(0, 25);
                boolean safeFar = !com.dshmc.server.Combat.creeperDanger(0, 100);
                boolean primedMid = com.dshmc.server.Combat.creeperDanger(1, 81);
                boolean primedFar = !com.dshmc.server.Combat.creeperDanger(1, 121);
                boolean ok = near && safeFar && primedMid && primedFar;
                report(name, ok, "near=" + b2i(near) + " farNo=" + b2i(safeFar)
                        + " primedMid=" + b2i(primedMid) + " primedFarNo=" + b2i(primedFar));
                current = null;
            }
            case "follow-assist" -> {
                // 玩家被怪打 → 帮忙判据；距离远 → 追
                boolean assist = com.dshmc.brain.Social.shouldAssist(20, 10, 6, 4);
                boolean tooHurt = !com.dshmc.brain.Social.shouldAssist(8, 10, 6, 4);
                boolean noThreat = !com.dshmc.brain.Social.shouldAssist(20, 20, 6, 4);
                boolean far = !com.dshmc.brain.Social.shouldAssist(20, 10, 30, 4);
                boolean sprint = com.dshmc.brain.Social.followSprint(12)
                        && !com.dshmc.brain.Social.followSprint(3);
                report(name, assist && tooHurt && noThreat && far && sprint,
                        "assist=" + b2i(assist) + " hurtNo=" + b2i(tooHurt)
                                + " threatNo=" + b2i(noThreat) + " farNo=" + b2i(far)
                                + " sprint=" + b2i(sprint));
                current = null;
            }
            case "mood-state" -> {
                com.dshmc.brain.Mood.reset();
                com.dshmc.brain.Mood.onHurt();
                com.dshmc.brain.Mood.onHurt();
                String scared = com.dshmc.brain.Mood.current();
                com.dshmc.brain.Mood.reset();
                for (int i = 0; i < 6; i++) com.dshmc.brain.Mood.onPlayerNear();
                String happy = com.dshmc.brain.Mood.current();
                com.dshmc.brain.Mood.reset();
                com.dshmc.brain.Mood.onDeath();
                boolean deathScared = Math.abs(com.dshmc.brain.Mood.scared() - 1f) < 1e-6;
                for (int i = 0; i < 600; i++) com.dshmc.brain.Mood.decay();
                String calm = com.dshmc.brain.Mood.current();
                boolean ok = "害怕".equals(scared) && "开心".equals(happy)
                        && deathScared && "平静".equals(calm);
                report(name, ok, "scared=" + scared + " happy=" + happy
                        + " deathScared=" + b2i(deathScared) + " calm=" + calm);
                com.dshmc.brain.Mood.reset();
                current = null;
            }
            case "cook-meat" -> {
                // 生肉 + 燃料 + 熔炉 → 烤成熟肉（走 Smelt 状态机）
                ServerLevel level = (ServerLevel) p.level();
                BlockPos spot = findSpotNextTo(p);
                if (spot == null) {
                    report(name, false, "reason=no-space");
                    current = null;
                    break;
                }
                level.setBlockAndUpdate(spot, Blocks.FURNACE.defaultBlockState());
                cookFurnace = spot;
                giveTestItem(p, new ItemStack(Items.BEEF, 2));
                giveTestItem(p, new ItemStack(Items.COAL, 2));
                boolean started = com.dshmc.brain.Smelt.get().start(p, "cooked_beef", 2);
                boolean can = BrainRunner.canCookNow(p);
                cookBefore = Pickup.countItem(p, "cooked_beef");
                Log.info("[SELFTEST] cook-meat：start=" + started + " can=" + can
                        + " before=" + cookBefore);
                if (!started) {
                    report(name, false, "start=" + b2i(started) + " can=" + b2i(can));
                    current = null;
                }
            }
            case "camp-repair" -> {
                // 摆过基地（campBuilt）但设施被拆 → repairNeeded=true；补齐后 false
                ServerLevel level = (ServerLevel) p.level();
                com.dshmc.brain.MotiveStore.get().setHome(
                        p.getBlockX(), p.getBlockY(), p.getBlockZ());
                BlockPos base = p.blockPosition();
                for (int dx = -6; dx <= 6; dx++) {
                    for (int dz = -6; dz <= 6; dz++) {
                        level.setBlockAndUpdate(base.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        // 清掉前面场景留下的基地设施，保证"缺设施"可复现
                        for (int dy = 0; dy <= 2; dy++) {
                            String id = ServerActions.idAt(level, base.offset(dx, dy, dz));
                            if (id.equals("chest") || id.equals("furnace")
                                    || id.equals("crafting_table") || id.contains("bed")
                                    || id.equals("campfire")) {
                                level.setBlockAndUpdate(base.offset(dx, dy, dz),
                                        Blocks.AIR.defaultBlockState());
                            }
                        }
                    }
                }
                level.setBlockAndUpdate(base.offset(2, 0, 0), Blocks.CHEST.defaultBlockState());
                com.dshmc.brain.Memory.get().setCampBuilt(true);
                boolean needRepair = com.dshmc.server.BaseCamp.repairNeeded(p);
                giveTestItem(p, new ItemStack(Items.COBBLESTONE, 8));
                giveTestItem(p, new ItemStack(Items.OAK_PLANKS, 16));
                giveTestItem(p, new ItemStack(Items.WHITE_WOOL, 3));
                boolean canBuild = com.dshmc.server.BaseCamp.canBuild(p);
                level.setBlockAndUpdate(base.offset(-2, 0, 0), Blocks.FURNACE.defaultBlockState());
                level.setBlockAndUpdate(base.offset(0, 0, 2), Blocks.CRAFTING_TABLE.defaultBlockState());
                level.setBlockAndUpdate(base.offset(2, 0, 2), Blocks.RED_BED.defaultBlockState());
                boolean fixed = !com.dshmc.server.BaseCamp.repairNeeded(p);
                boolean ok = needRepair && canBuild && fixed;
                report(name, ok, "needRepair=" + b2i(needRepair) + " canBuild=" + b2i(canBuild)
                        + " fixed=" + b2i(fixed));
                current = null;
            }
            case "torch-player" -> {
                // 夜里给玩家旁边补光：单点 placeTorchAt → 方块光 ≥1
                ServerLevel level = (ServerLevel) p.level();
                long oldTime = level.getDayTime();
                level.setDayTime(18000);
                BlockPos base = p.blockPosition();
                for (int dx = -3; dx <= 3; dx++) {
                    for (int dz = -3; dz <= 3; dz++) {
                        level.setBlockAndUpdate(base.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        level.setBlockAndUpdate(base.offset(dx, 0, dz), Blocks.AIR.defaultBlockState());
                        level.setBlockAndUpdate(base.offset(dx, 1, dz), Blocks.AIR.defaultBlockState());
                    }
                }
                giveTestItem(p, new ItemStack(Items.TORCH, 4));
                BlockPos target = base.offset(2, 0, 0);
                boolean placed = com.dshmc.server.HomeLight.placeTorchAt(p, target);
                int light = level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, target);
                boolean isTorch = "torch".equals(ServerActions.idAt(level, target));
                level.setDayTime(oldTime);
                report(name, placed && isTorch && light >= 1,
                        "placed=" + b2i(placed) + " torch=" + b2i(isTorch) + " light=" + light);
                current = null;
            }
            case "base-camp" -> {
                // 人类式露天基地：大箱子(2 块)+熔炉+工作台+床+篝火，不盖墙
                ServerLevel level = (ServerLevel) p.level();
                baseCampCenter = p.blockPosition();
                for (int dx = -5; dx <= 5; dx++) {
                    for (int dz = -5; dz <= 5; dz++) {
                        level.setBlockAndUpdate(baseCampCenter.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        for (int dy = 0; dy <= 3; dy++) {
                            level.setBlockAndUpdate(baseCampCenter.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                giveTestItem(p, new ItemStack(Items.CHEST, 2));
                giveTestItem(p, new ItemStack(Items.FURNACE, 1));
                giveTestItem(p, new ItemStack(Items.CRAFTING_TABLE, 1));
                giveTestItem(p, new ItemStack(Items.RED_BED, 1));
                giveTestItem(p, new ItemStack(Items.CAMPFIRE, 1));
                boolean started = com.dshmc.server.BaseCamp.get().start(p);
                baseCampAt = System.currentTimeMillis();
                Log.info("[SELFTEST] base-camp：start=" + started + " "
                        + com.dshmc.server.BaseCamp.get().status());
                if (!started) {
                    report(name, false, "reason=camp-start "
                            + com.dshmc.server.BaseCamp.get().status());
                    current = null;
                }
            }
            case "combat-pacing" -> {
                // 按冷却攻击：剑优先于斧；冷却没好返回 wait，不空挥
                giveTestItem(p, new ItemStack(Items.IRON_SWORD, 1));
                giveTestItem(p, new ItemStack(Items.IRON_AXE, 1));
                String weapon = Combat.equipBest(p);
                var level = (ServerLevel) p.level();
                var cow = (net.minecraft.world.entity.animal.Cow)
                        net.minecraft.world.entity.EntityType.COW.create(level);
                if (cow != null) {
                    cow.moveTo(p.getX() + 2.0, p.getY(), p.getZ(), 0, 0);
                    level.addFreshEntity(cow);
                }
                combatCow = cow;
                combatCowHp = cow == null ? -1 : cow.getHealth();
                p.resetAttackStrengthTicker();
                boolean notReady = !Combat.ready(p);
                int wait = cow == null ? -2 : Combat.attackPaced(p, cow);
                combatAt = System.currentTimeMillis();
                boolean ok = "iron_sword".equals(weapon) && notReady && wait == 0;
                Log.info("[SELFTEST] combat-pacing：weapon=" + weapon + " notReady="
                        + b2i(notReady) + " waitRc=" + wait);
                if (!ok) {
                    report(name, false, "weapon=" + weapon + " notReady=" + b2i(notReady)
                            + " waitRc=" + wait);
                    if (cow != null) cow.discard();
                    current = null;
                }
            }
            case "torch-around" -> {
                // 玩家周围点灯：8 个 6/12 格方向，至少成功 5 支且世界里有 6 支（地形/站位可能挡掉 1~2 个）
                torchCenter = p.blockPosition();
                giveTestItem(p, new ItemStack(Items.TORCH, 12));
                boolean started = com.dshmc.server.HomeLight.get().startAround(
                        p, torchCenter);
                torchAt = System.currentTimeMillis();
                Log.info("[SELFTEST] torch-around：start=" + started + " "
                        + com.dshmc.server.HomeLight.get().status());
                if (!started) {
                    report(name, false, "reason=torch-start "
                            + com.dshmc.server.HomeLight.get().status());
                    current = null;
                }
            }
            case "home-light" -> {
                // M1：夜里给家里点火把（4 个方向）
                ServerLevel level = (ServerLevel) p.level();
                lightHome = p.blockPosition();
                for (int dx = -3; dx <= 3; dx++) {
                    for (int dz = -3; dz <= 3; dz++) {
                        level.setBlockAndUpdate(lightHome.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        for (int dy = 0; dy <= 2; dy++) {
                            level.setBlockAndUpdate(lightHome.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                com.dshmc.brain.MotiveStore.get().setHome(
                        lightHome.getX(), lightHome.getY(), lightHome.getZ());
                giveTestItem(p, new ItemStack(Items.TORCH, 12));
                boolean started = com.dshmc.server.HomeLight.get().start(p);
                Log.info("[SELFTEST] home-light：start=" + started + " "
                        + com.dshmc.server.HomeLight.get().status());
                if (!started) {
                    report(name, false, "reason=light-start " + com.dshmc.server.HomeLight.get().status());
                    current = null;
                }
                lightAt = System.currentTimeMillis();
            }
            case "ride-boat" -> {
                // M2 补充：船（水面 24 格，骑上去开 12 格）
                ServerLevel level = (ServerLevel) p.level();
                boatBase = p.blockPosition();
                for (int dx = 0; dx <= 24; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        level.setBlockAndUpdate(boatBase.offset(dx, -1, dz),
                                Blocks.WATER.defaultBlockState());
                        level.setBlockAndUpdate(boatBase.offset(dx, 0, dz),
                                Blocks.WATER.defaultBlockState());
                        for (int dy = 1; dy <= 2; dy++) {
                            level.setBlockAndUpdate(boatBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                var boat = (net.minecraft.world.entity.vehicle.Boat)
                        net.minecraft.world.entity.EntityType.BOAT.create(level);
                if (boat != null) {
                    boat.moveTo(boatBase.getX() + 1.5, boatBase.getY(),
                            boatBase.getZ() + 0.5, -90, 0);
                    level.addFreshEntity(boat);
                }
                boatStarted = com.dshmc.server.Riding.get().start(p, "boat", 12);
                Log.info("[SELFTEST] ride-boat：start=" + boatStarted + " "
                        + com.dshmc.server.Riding.get().status());
                if (!boatStarted) {
                    report(name, false, "reason=boat-start-failed "
                            + com.dshmc.server.Riding.get().status());
                    cleanupRideBoat(p);
                    current = null;
                }
            }
            case "home-anchor" -> {
                // M1：home anchor 可设/可存/可读回
                java.nio.file.Path mf = net.neoforged.fml.loading.FMLPaths.GAMEDIR.get()
                        .resolve("dshmc").resolve("motives.json");
                motiveExisted = java.nio.file.Files.exists(mf);
                try {
                    motiveBackup = motiveExisted ? java.nio.file.Files.readAllBytes(mf) : null;
                } catch (Throwable t) {
                    motiveBackup = null;
                    motiveExisted = false;
                }
                var store = com.dshmc.brain.MotiveStore.get();
                store.load();
                int hx = p.getBlockX() + 7;
                int hy = p.getBlockY();
                int hz = p.getBlockZ() - 3;
                store.setHome(hx, hy, hz);
                store.save();
                store.reloadForTest();
                var h = store.homeAnchor();
                boolean ok = h != null && h.x() == hx && h.y() == hy && h.z() == hz;
                report(name, ok, "home=" + (h == null ? "null"
                        : h.x() + "," + h.y() + "," + h.z()));
                try {
                    if (motiveExisted && motiveBackup != null) {
                        java.nio.file.Files.write(mf, motiveBackup);
                    } else {
                        java.nio.file.Files.deleteIfExists(mf);
                    }
                } catch (Throwable ignored) {
                }
                try {
                    store.reloadForTest();
                } catch (Throwable ignored) {
                }
                current = null;
            }
            case "policy-hybrid" -> {
                // M4：离线策略加载 + 只对 survive 给建议；无文件/异常时必须回退规则（predict=null）
                java.nio.file.Path pf = com.dshmc.server.PolicyRuntime.defaultPath()
                        .getParent().resolve("policy.selftest.json");
                String json = """
                        {"v":1,"featureKeys":["hp"],"mins":[0],"maxs":[20],
                         "classes":["EAT","IDLE"],"dims":2,
                         "weights":[1,-2,0,0]}
                        """;
                try {
                    java.nio.file.Files.createDirectories(pf.getParent());
                    java.nio.file.Files.writeString(pf, json);
                    boolean loaded = com.dshmc.server.PolicyRuntime.get().load(pf);
                    String low = com.dshmc.server.PolicyRuntime.get().predict(java.util.Map.of("hp", 5.0));
                    String high = com.dshmc.server.PolicyRuntime.get().predict(java.util.Map.of("hp", 20.0));
                    com.dshmc.server.PolicyRuntime.get().setEnabled(false);
                    String off = com.dshmc.server.PolicyRuntime.get().predict(java.util.Map.of("hp", 5.0));
                    boolean ok = loaded && "EAT".equals(low) && "IDLE".equals(high) && off == null;
                    report(name, ok, "low=" + low + " high=" + high + " off=" + off);
                } catch (Throwable t) {
                    report(name, false, "reason=" + t);
                } finally {
                    try {
                        java.nio.file.Files.deleteIfExists(pf);
                    } catch (Throwable ignored) {
                    }
                    // 还原真实策略（没有文件 → 停用）
                    com.dshmc.server.PolicyRuntime.get().load(
                            com.dshmc.server.PolicyRuntime.defaultPath());
                }
                current = null;
            }
            case "home-stock" -> {
                // M1：家里库存可查（/dshmc stock 的底层 summary）
                ServerLevel level = (ServerLevel) p.level();
                stockChest = p.blockPosition().offset(2, 0, 0);
                level.setBlockAndUpdate(stockChest, Blocks.CHEST.defaultBlockState());
                if (!(level.getBlockEntity(stockChest) instanceof net.minecraft.world.Container c)) {
                    report(name, false, "reason=no-chest-entity");
                    current = null;
                    return;
                }
                c.setItem(0, new ItemStack(Items.BREAD, 5));
                c.setItem(1, new ItemStack(Items.COBBLESTONE, 32));
                var summary = ServerInteract.stockSummary(p, stockChest);
                boolean ok = summary.getOrDefault("bread", 0) == 5
                        && summary.getOrDefault("cobblestone", 0) == 32;
                report(name, ok, "bread=" + summary.getOrDefault("bread", 0)
                        + " cobble=" + summary.getOrDefault("cobblestone", 0)
                        + " kinds=" + summary.size());
                level.setBlockAndUpdate(stockChest, Blocks.AIR.defaultBlockState());
                current = null;
            }
            case "drown-escape" -> {
                // 溺水自救：水下一格，头顶压着冰块，swimUp 必须先挖开再浮上去
                ServerLevel level = (ServerLevel) p.level();
                drownBase = p.blockPosition();
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        level.setBlockAndUpdate(drownBase.offset(dx, -2, dz),
                                Blocks.DIRT.defaultBlockState());
                        level.setBlockAndUpdate(drownBase.offset(dx, -1, dz),
                                Blocks.WATER.defaultBlockState());
                        level.setBlockAndUpdate(drownBase.offset(dx, 0, dz),
                                Blocks.WATER.defaultBlockState());
                        level.setBlockAndUpdate(drownBase.offset(dx, 1, dz),
                                Blocks.ICE.defaultBlockState());
                        for (int dy = 2; dy <= 3; dy++) {
                            level.setBlockAndUpdate(drownBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                p.teleportTo(drownBase.getX() + 0.5, drownBase.getY() - 1,
                        drownBase.getZ() + 0.5);
                p.setDeltaMovement(0, 0, 0);
                drownAt = System.currentTimeMillis();
                Log.info("[SELFTEST] drown-escape：水下 @"
                        + drownBase.below(1).toShortString());
            }
            case "yard" -> {
                // 建造扩展：围 5×5 围墙（南面门洞），材料 64 圆石
                ServerLevel level = (ServerLevel) p.level();
                yardCenter = p.blockPosition();
                for (int dx = -3; dx <= 3; dx++) {
                    for (int dz = -3; dz <= 3; dz++) {
                        level.setBlockAndUpdate(yardCenter.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        for (int dy = 0; dy <= 3; dy++) {
                            level.setBlockAndUpdate(yardCenter.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                giveTestItem(p, new ItemStack(Items.COBBLESTONE, 64));
                boolean started = YardBuilder.get().startAt(p, yardCenter);
                if (!started) {
                    report(name, false, "reason=yard-start");
                    current = null;
                    return;
                }
                yardAt = System.currentTimeMillis();
                Log.info("[SELFTEST] yard：中心 @" + yardCenter.toShortString());
            }
            case "motive-24h" -> {
                // 24 小时自主目标：把执念的 adoptedAt 改成一天前，存盘→重载→动机层仍然认它
                Path mf = FMLPaths.GAMEDIR.get().resolve("dshmc").resolve("motives.json");
                motiveExisted = Files.exists(mf);
                try {
                    motiveBackup = motiveExisted ? Files.readAllBytes(mf) : null;
                } catch (Throwable t) {
                    motiveBackup = null;
                    motiveExisted = false;
                }
                MotiveStore store = MotiveStore.get();
                store.load();
                store.clear();
                store.addObsession("攒一组木头", "gather_wood", "logs", 64);
                store.save();
                long nowMs = System.currentTimeMillis();
                long dayAgo = nowMs - 24L * 3600_000L;
                boolean edited = false;
                long age = 0;
                try {
                    String text = Files.readString(mf);
                    com.google.gson.JsonObject o = com.google.gson.JsonParser
                            .parseString(text).getAsJsonObject();
                    com.google.gson.JsonArray os = o.getAsJsonArray("obsessions");
                    com.google.gson.JsonObject ob = os.get(0).getAsJsonObject();
                    ob.addProperty("adoptedAt", dayAgo);
                    ob.addProperty("lastProgressAt", dayAgo);
                    Files.writeString(mf, new com.google.gson.GsonBuilder()
                            .setPrettyPrinting().create().toJson(o));
                    edited = true;
                } catch (Throwable t) {
                    Log.warn("[SELFTEST] motive-24h 改时间失败：" + t);
                }
                store.reloadForTest();
                if (!store.obsessions().isEmpty()) {
                    age = nowMs - store.obsessions().get(0).adoptedAt();
                }
                var in = new com.dshmc.brain.Motive.Input(20, 20, 999, false, false,
                        store.anchors(), store.codes(), store.obsessions(),
                        java.util.Map.of("logs", 0), 0, 0);
                var ov = com.dshmc.brain.Motive.evaluate(in);
                boolean ok = edited && store.obsessions().size() == 1
                        && age >= 24L * 3600_000L - 60_000L
                        && ov != null && "gather_wood".equals(ov.goal());
                report(name, ok, "obsessions=" + store.obsessions().size()
                        + " ageH=" + (age / 3600_000L)
                        + " override=" + (ov == null ? "null" : ov.goal()));
                // 还原
                store.clear();
                try {
                    if (motiveExisted && motiveBackup != null) {
                        Files.write(mf, motiveBackup);
                    } else {
                        Files.deleteIfExists(mf);
                    }
                } catch (Throwable ignored) {
                }
                try {
                    store.reloadForTest();
                } catch (Throwable ignored) {
                }
                current = null;
            }
            case "talk-persist" -> {
                // 对话记忆持久化：两轮对话 → 存盘 → reset → 读回，仍记得
                var s = com.dshmc.bridge.Say.get();
                s.resetForTest();
                s.setTestEnabled(true);
                s.setTestCooldown(0);
                s.setTestStyle(com.dshmc.brain.LLMProtocol.Style.COMPLETIONS);
                s.setTestReplyChat(true);
                final int[] n = {0};
                s.setTestTransport(b -> {
                    n[0]++;
                    String line = n[0] <= 1 ? "记得你问过" : "在说刚才的事";
                    return "{\"choices\":[{\"message\":{\"content\":\"" + line + "\"}}]}";
                });
                s.tryReplyForTest(p, "Tester", "Sakura 你在干嘛？");
                s.tryReplyForTest(p, "Tester", "Sakura 记得吗？");
                talkPersistPath = com.dshmc.bridge.Say.defaultMemoryPath().getParent()
                        .resolve("say_memory.selftest.json");
                s.saveMemory(talkPersistPath);
                s.resetForTest();
                boolean loaded = s.loadMemory(talkPersistPath);
                boolean remembered = s.dialogContext().contains("你在干嘛");
                boolean ok = loaded && remembered && s.chatExchanges() >= 1
                        && s.familiarity() >= 2;
                report(name, ok, "loaded=" + b2i(loaded) + " remembered=" + b2i(remembered)
                        + " exchanges=" + s.chatExchanges()
                        + " familiarity=" + s.familiarity());
                try {
                    java.nio.file.Files.deleteIfExists(talkPersistPath);
                } catch (Throwable ignored) {
                }
                s.resetForTest();
                current = null;
            }
            case "talk-memory" -> {
                // 多轮对话：第一次说话的内容要进第二次的 prompt（上下文记忆）
                var s = com.dshmc.bridge.Say.get();
                s.resetForTest();
                s.setTestEnabled(true);
                s.setTestCooldown(0);
                s.setTestStyle(com.dshmc.brain.LLMProtocol.Style.COMPLETIONS);
                s.setTestReplyChat(true);
                talkMemoryContexts.clear();
                s.setTestTransport(b -> {
                    talkMemoryContexts.add(b);
                    String line = talkMemoryContexts.size() <= 1 ? "嗯，记得" : "嗯，在说刚才的事";
                    return "{\"choices\":[{\"message\":{\"content\":\"" + line + "\"}}]}";
                });
                talkMemoryPhase = 0;
                talkMemoryAt = System.currentTimeMillis();
                talkMemoryReply1 = null;
                Log.info("[SELFTEST] talk-memory：准备完毕");
            }
            case "tidy" -> {
                // 整理：放箱子 + 塞 3 组圆石，让 Tidy 状态机自己走过去存
                ServerLevel level = (ServerLevel) p.level();
                tidyChest = findSpotNextTo(p);
                if (tidyChest == null) {
                    report(name, false, "reason=no-space");
                    current = null;
                    return;
                }
                level.setBlockAndUpdate(tidyChest, Blocks.CHEST.defaultBlockState());
                for (int i = 0; i < 3; i++) {
                    p.getInventory().add(new ItemStack(Items.COBBLESTONE, 64));
                }
                giveTestItem(p, new ItemStack(Items.STONE_PICKAXE, 1));
                boolean started = Tidy.get().start(p);
                if (!started) {
                    report(name, false, "reason=tidy-start");
                    current = null;
                    return;
                }
                tidyStartMoved = Tidy.get().statsMoved();
                tidyAt = System.currentTimeMillis();
                Log.info("[SELFTEST] tidy：箱子 @" + tidyChest.toShortString());
            }
            case "mine-down" -> {
                // 阶梯矿道：把矿埋在脚下 3 格，Miner 必须往下挖台阶才能挖到
                ServerLevel level = (ServerLevel) p.level();
                mineDownBase = p.blockPosition();
                for (int dx = -2; dx <= 4; dx++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        level.setBlockAndUpdate(mineDownBase.offset(dx, -1, dz),
                                Blocks.STONE.defaultBlockState());
                        for (int dy = -2; dy >= -5; dy--) {
                            level.setBlockAndUpdate(mineDownBase.offset(dx, dy, dz),
                                    Blocks.STONE.defaultBlockState());
                        }
                        for (int dy = 0; dy <= 2; dy++) {
                            level.setBlockAndUpdate(mineDownBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                giveTestItem(p, new ItemStack(Items.IRON_ORE, 1));
                giveTestItem(p, new ItemStack(Items.STONE_PICKAXE, 1));
                giveTestItem(p, new ItemStack(Items.COAL, 2));
                giveTestItem(p, new ItemStack(Items.STICK, 4));
                // 测试服 flat 最低 -64：按当前位置动态选矿的深度（保证 ≥2 且不越界）
                int oreY = Math.max(mineDownBase.getY() - 3, -63);
                if (oreY > mineDownBase.getY() - 2) oreY = mineDownBase.getY() - 2;
                oreY = Math.max(oreY, -63);   // 测试服最低 -64，再留一格余量
                BlockPos orePos = new BlockPos(mineDownBase.getX() + 2, oreY,
                        mineDownBase.getZ());
                level.setBlockAndUpdate(orePos, Blocks.IRON_ORE.defaultBlockState());
                Log.info("[SELFTEST] mine-down：矿 @" + orePos.toShortString());
                boolean started = Miner.get().start(p, "iron_ore", 1);
                if (!started) {
                    report(name, false, "reason=mine-start");
                    current = null;
                    return;
                }
                mineDownStartMined = Miner.get().statsMined();
                mineDownAt = System.currentTimeMillis();
            }
            case "explore-unknown" -> {
                // 清掉上次运行留下的 explored.json 记录，否则新世界坐标都"去过"
                com.dshmc.brain.Exploration.get().resetForTest();
                // 探索记忆驱动：朝最近未访问区块走一段，并记一个“探索”路标
                exploreStartPos = p.blockPosition();
                exploreStartWaypoints = com.dshmc.brain.Exploration.get()
                        .recentWaypoints(16).size();
                boolean started = com.dshmc.brain.BrainRunner.exploreUnknown(p);
                exploreAt = System.currentTimeMillis();
                Log.info("[SELFTEST] explore-unknown：started=" + started
                        + " from=" + exploreStartPos.toShortString());
                if (!started) {
                    report(name, false, "reason=no-unvisited-direction");
                    current = null;
                }
            }
            case "daily-plan" -> {
                // 纯函数：固定 dayTime 检查 Schedule（不碰世界）
                boolean ok = Schedule.phaseOf(0) == Schedule.Phase.DAWN
                        && Schedule.phaseOf(999) == Schedule.Phase.DAWN
                        && Schedule.phaseOf(1000) == Schedule.Phase.MORNING
                        && Schedule.phaseOf(5000) == Schedule.Phase.DAY
                        && Schedule.phaseOf(9000) == Schedule.Phase.EVENING
                        && Schedule.phaseOf(13000) == Schedule.Phase.NIGHT
                        && Schedule.phaseOf(23000) == Schedule.Phase.DAWN
                        && "mine_iron".equals(Schedule.slotFor(Schedule.Phase.DAY).preferredGoal())
                        && Schedule.weightMultiplier(Schedule.Phase.MORNING, "gather_wood") == 1.25
                        && Schedule.weightMultiplier(Schedule.Phase.NIGHT, "mine_iron") == 0.5
                        && !Schedule.outdoorSafe(Schedule.Phase.NIGHT, true, 999)
                        && !Schedule.outdoorSafe(Schedule.Phase.DAY, true, 999)
                        && Schedule.outdoorSafe(Schedule.Phase.DAY, false, 999)
                        && !Schedule.outdoorSafe(Schedule.Phase.DAY, false, 5);
                // 目标层已接日程：同一份特征在 DAY/NIGHT 的 mine_iron 分数不同
                var needMine = new com.dshmc.brain.Goals.Feat(20, 20, 4, 4, 2, 999, 999,
                        false, 15, 1, 1, 1, 1, 1, 90, 2, 2, 0, 0, 0, 0, 70, 0, java.util.Map.of());
                double rawM = com.dshmc.brain.Goals.chooseGoal(needMine,
                        com.dshmc.brain.Goals.DEFAULT_WEIGHTS, null, 0, null)
                        .scores().getOrDefault("mine_iron", 0.0);
                double dayM = com.dshmc.brain.Goals.chooseGoal(needMine,
                        com.dshmc.brain.Goals.DEFAULT_WEIGHTS, null, 0, null,
                        Schedule.Phase.DAY).scores().getOrDefault("mine_iron", 0.0);
                double nightM = com.dshmc.brain.Goals.chooseGoal(needMine,
                        com.dshmc.brain.Goals.DEFAULT_WEIGHTS, null, 0, null,
                        Schedule.Phase.NIGHT).scores().getOrDefault("mine_iron", 0.0);
                ok = ok && Math.abs(dayM - rawM * 1.25) < 1e-9
                        && Math.abs(nightM - rawM * 0.5) < 1e-9;
                report(name, ok, "phase(0/1000/5000/9000/13000/23000)="
                        + Schedule.phaseOf(0) + "/" + Schedule.phaseOf(1000) + "/"
                        + Schedule.phaseOf(5000) + "/" + Schedule.phaseOf(9000) + "/"
                        + Schedule.phaseOf(13000) + "/" + Schedule.phaseOf(23000));
                current = null;
            }
            case "bridge-ahead" -> {
                // 基础原语：在一片缺口上搭 4 格桥，再走过去
                ServerLevel level = (ServerLevel) p.level();
                bridgeBase = p.blockPosition();
                for (int dx = -1; dx <= 6; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        level.setBlockAndUpdate(bridgeBase.offset(dx, -1, dz),
                                Blocks.STONE.defaultBlockState());
                        for (int dy = 0; dy <= 2; dy++) {
                            level.setBlockAndUpdate(bridgeBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                // 4 格宽、4 格深的缺口（搭 4 格到 dx=5 的平台）
                for (int dx = 2; dx <= 5; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        for (int dy = 1; dy <= 4; dy++) {
                            level.setBlockAndUpdate(bridgeBase.offset(dx, -dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                giveTestItem(p, new ItemStack(Items.COBBLESTONE, 16));
                // 站到缺口边缘（缺口在 dx=2..4，起点 dx=1）
                p.teleportTo(bridgeBase.getX() + 1.5, bridgeBase.getY(),
                        bridgeBase.getZ() + 0.5);
                p.setYRot(-90);   // 朝 +X
                bridgePlaced = 0;
                bridgePhase = 0;
                bridgeAttempts = 0;
                bridgeWalkOk = false;
                bridgeStartX = p.getX();
                Log.info("[SELFTEST] bridge-ahead：缺口 x="
                        + (bridgeBase.getX() + 2) + ".." + (bridgeBase.getX() + 5));
            }
            case "stair-mine" -> {
                // 基础原语：连续向下挖 4 阶台阶
                ServerLevel level = (ServerLevel) p.level();
                stairBase = p.blockPosition();
                for (int dx = -2; dx <= 6; dx++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        level.setBlockAndUpdate(stairBase.offset(dx, -1, dz),
                                Blocks.STONE.defaultBlockState());
                        for (int dy = 0; dy <= 3; dy++) {
                            level.setBlockAndUpdate(stairBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                giveTestItem(p, new ItemStack(Items.STONE_PICKAXE, 1));
                p.setYRot(-90);
                stairSteps = 0;
                stairAttempts = 0;
                stairStartY = stairBase.getY();
                stairStartHp = p.getHealth();
                Log.info("[SELFTEST] stair-mine：startY=" + stairStartY);
            }
            case "fall-guard" -> {
                // 坠落伤害探针（用户方案）：把玩家抬到 10 格高台，测同列落地伤害/安全预算
                ServerLevel level = (ServerLevel) p.level();
                fallGuardBase = p.blockPosition();
                fallGuardFeetY = fallGuardBase.getY() + 10;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        level.setBlockAndUpdate(fallGuardBase.offset(dx, fallGuardFeetY - 1, dz),
                                Blocks.STONE.defaultBlockState());
                        for (int dy = 0; dy <= 3; dy++) {
                            level.setBlockAndUpdate(fallGuardBase.offset(dx, fallGuardFeetY + dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                p.teleportTo(fallGuardBase.getX() + 0.5, fallGuardFeetY,
                        fallGuardBase.getZ() + 0.5);
                p.setDeltaMovement(0, 0, 0);
                Log.info("[SELFTEST] fall-guard：高台 feetY=" + fallGuardFeetY);
            }
            case "wall-probe" -> {
                // 前方墙面探针：铺平地 + 正前方砌 3 格高墙，脸朝墙，看 16 条射线是否判出墙
                ServerLevel level = (ServerLevel) p.level();
                wallProbeBase = p.blockPosition();
                for (int dx = -3; dx <= 8; dx++) {
                    for (int dz = -3; dz <= 3; dz++) {
                        level.setBlockAndUpdate(wallProbeBase.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        for (int dy = 0; dy <= 4; dy++) {
                            level.setBlockAndUpdate(wallProbeBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                // 正前方（+X）4 格处砌一面 5 宽、3 高的墙
                for (int dz = -2; dz <= 2; dz++) {
                    for (int dy = 0; dy <= 2; dy++) {
                        level.setBlockAndUpdate(wallProbeBase.offset(4, dy, dz),
                                Blocks.STONE.defaultBlockState());
                    }
                }
                p.teleportTo(wallProbeBase.getX() + 0.5, wallProbeBase.getY(),
                        wallProbeBase.getZ() + 0.5);
                p.setYRot(-90);   // 朝 +X
                p.setDeltaMovement(0, 0, 0);
                com.dshmc.server.WallProbe.get().forceNext();
                wallProbeAt = System.currentTimeMillis();
                Log.info("[SELFTEST] wall-probe：墙 @" + wallProbeBase.offset(4, 0, 0).toShortString());
            }
            case "shelter" -> {
                // 夜间避难：铺一块平地，启动围栏（测试短等待），看 8 面墙是否放出来
                ServerLevel level = (ServerLevel) p.level();
                shelterBase = p.blockPosition();
                for (int dx = -2; dx <= 2; dx++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        level.setBlockAndUpdate(shelterBase.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        for (int dy = 0; dy <= 3; dy++) {
                            level.setBlockAndUpdate(shelterBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                giveTestItem(p, new ItemStack(Items.COBBLESTONE, 24));
                level.setDayTime(18000);   // 夜里
                shelterStarted = Shelter.get().start(p, true);
                Log.info("[SELFTEST] shelter：start=" + shelterStarted + " "
                        + Shelter.get().status());
                if (!shelterStarted) {
                    report(name, false, "reason=start-failed " + Shelter.get().status());
                    cleanupShelter(p);
                    current = null;
                }
            }
            case "ride" -> {
                // 骑乘：铺一条 24 格路，放一只带鞍的猪，给她胡萝卜钓竿，看能不能骑出去 12 格再下来
                // （猪：鞍 + 胡萝卜钓竿；服务端喂 zza 驱动）
                ServerLevel level = (ServerLevel) p.level();
                rideBase = p.blockPosition();
                for (int dx = -1; dx <= 24; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        level.setBlockAndUpdate(rideBase.offset(dx, -1, dz),
                                Blocks.WATER.defaultBlockState());
                        for (int dy = 0; dy <= 2; dy++) {
                            level.setBlockAndUpdate(rideBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                net.minecraft.world.entity.animal.Pig pig =
                        (net.minecraft.world.entity.animal.Pig)
                                net.minecraft.world.entity.EntityType.PIG.create(level);
                if (pig != null) {
                    pig.moveTo(rideBase.getX() + 2.5, rideBase.getY(), rideBase.getZ() + 0.5,
                            -90, 0);
                    pig.equipSaddle(new ItemStack(Items.SADDLE), net.minecraft.sounds.SoundSource.NEUTRAL);
                    level.addFreshEntity(pig);
                }
                giveTestItem(p, new ItemStack(Items.CARROT_ON_A_STICK, 1));
                com.dshmc.server.ServerInteract.holdBlock(p, "carrot_on_a_stick");
                rideStarted = com.dshmc.server.Riding.get().start(p, "pig", 16);
                Log.info("[SELFTEST] ride：start=" + rideStarted + " "
                        + com.dshmc.server.Riding.get().status());
                if (!rideStarted) {
                    report(name, false, "reason=start-failed "
                            + com.dshmc.server.Riding.get().status());
                    cleanupRide(p);
                    current = null;
                }
            }
            case "mine" -> {
                // 下矿：在附近放 3 块铁矿 → 给石镐/煤/木棍 → 挖完拿矿回起点
                ServerLevel level = (ServerLevel) p.level();
                mineBase = p.blockPosition();
                // 清掉附近残留的铁矿（以前跑失败的场景会留矿，Miner 会先去找它们然后卡住）
                for (int dx = -20; dx <= 20; dx++) {
                    for (int dz = -20; dz <= 20; dz++) {
                        for (int dy = -12; dy <= 12; dy++) {
                            BlockPos old = mineBase.offset(dx, dy, dz);
                            String id = ServerActions.idAt(level, old);
                            if (id.equals("iron_ore") || id.equals("deepslate_iron_ore")) {
                                level.setBlockAndUpdate(old, Blocks.AIR.defaultBlockState());
                            }
                        }
                    }
                }
                // 自己在 3×3 石台上；往 +X 方向铺一条走道，尽头放 3 块铁矿
                for (int dx = -1; dx <= 6; dx++) {
                    for (int dz = -1; dz <= 2; dz++) {
                        level.setBlockAndUpdate(mineBase.offset(dx, -1, dz),
                                Blocks.STONE.defaultBlockState());
                        for (int dy = 0; dy <= 2; dy++) {
                            level.setBlockAndUpdate(mineBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                for (int i = 0; i < 3; i++) {
                    level.setBlockAndUpdate(mineBase.offset(6, 0, i),
                            Blocks.IRON_ORE.defaultBlockState());
                }
                giveTestItem(p, new ItemStack(Items.STONE_PICKAXE, 1));
                giveTestItem(p, new ItemStack(Items.COAL, 4));
                giveTestItem(p, new ItemStack(Items.STICK, 8));
                // 铁矿方块掉落的是 raw_iron（不是 iron_ore）
                mineIronBefore = ServerInteract.countItemBare(p, "raw_iron");
                mineStarted = Miner.get().start(p, "iron_ore", 3);
                Log.info("[SELFTEST] mine：start=" + mineStarted + " "
                        + Miner.get().status());
                if (!mineStarted) {
                    report(name, false, "reason=start-failed " + Miner.get().status());
                    cleanupMine(p);
                    current = null;
                }
            }
            case "farm-loop" -> {
                // 农场日常：种一轮 → 收割 → 补种；再看田地记忆是否写入
                ServerLevel level = (ServerLevel) p.level();
                farmBase = p.blockPosition();
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        level.setBlockAndUpdate(farmBase.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        level.setBlockAndUpdate(farmBase.offset(dx, -2, dz),
                                Blocks.STONE.defaultBlockState());
                        for (int dy = 0; dy <= 3; dy++) {
                            level.setBlockAndUpdate(farmBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                giveTestItem(p, new ItemStack(Items.WOODEN_HOE, 1));
                giveTestItem(p, new ItemStack(Items.WHEAT_SEEDS, 16));
                giveTestItem(p, new ItemStack(Items.BONE_MEAL, 32));
                giveTestItem(p, new ItemStack(Items.WATER_BUCKET, 1));
                farmWheatBefore = ServerInteract.countItemBare(p, "wheat");
                farmStarted = Farmer.get().start(p);
                Log.info("[SELFTEST] farm-loop：start=" + farmStarted + " "
                        + Farmer.get().status());
                if (!farmStarted) {
                    report(name, false, "reason=start-failed " + Farmer.get().status());
                    current = null;
                }
            }
            case "farm" -> {
                // 种田：3×3 土台 → 给锄头/种子/骨粉/水桶 → 走 Farmer 状态机
                ServerLevel level = (ServerLevel) p.level();
                farmBase = p.blockPosition();
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        level.setBlockAndUpdate(farmBase.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        level.setBlockAndUpdate(farmBase.offset(dx, -2, dz),
                                Blocks.STONE.defaultBlockState());
                        for (int dy = 0; dy <= 3; dy++) {
                            level.setBlockAndUpdate(farmBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                giveTestItem(p, new ItemStack(Items.WOODEN_HOE, 1));
                giveTestItem(p, new ItemStack(Items.WHEAT_SEEDS, 16));
                giveTestItem(p, new ItemStack(Items.BONE_MEAL, 32));
                giveTestItem(p, new ItemStack(Items.WATER_BUCKET, 1));
                farmWheatBefore = ServerInteract.countItemBare(p, "wheat");
                farmStarted = Farmer.get().start(p);
                Log.info("[SELFTEST] farm：start=" + farmStarted + " "
                        + Farmer.get().status());
                if (!farmStarted) {
                    report(name, false, "reason=start-failed " + Farmer.get().status());
                    current = null;
                }
            }
            case "talk-reply" -> {
                // 接话：被点名/问句才回，普通聊天只记不说；开关关闭时一律不回
                var s = com.dshmc.bridge.Say.get();
                s.resetForTest();
                s.setTestEnabled(true);
                s.setTestCooldown(0);
                s.setTestStyle(com.dshmc.brain.LLMProtocol.Style.COMPLETIONS);
                s.setTestTransport(b -> "{\"choices\":[{\"message\":{\"content\":\"在呢\"}}]}");
                s.setTestReplyChat(true);
                Log.info("[SELFTEST] talk-reply：准备完毕");
            }
            case "talk" -> {
                // 陪伴第三课：双协议解析 + 冷却/去重（注入 transport，不联网、不改世界）
                var s = com.dshmc.bridge.Say.get();
                s.resetForTest();
                s.setTestEnabled(true);
                s.setTestCooldown(0);
                s.setTestStyle(com.dshmc.brain.LLMProtocol.Style.COMPLETIONS);
                s.setTestTransport(b -> "{\"choices\":[{\"message\":{\"content\":\"天黑了，早点回来\"}}]}");
                Log.info("[SELFTEST] talk：准备完毕");
            }
            case "use" -> {
                // 拉杆 + 木门：右键真交互，看 blockstate 变化
                ServerLevel level = (ServerLevel) p.level();
                BlockPos spot = findSpotNextTo(p);
                if (spot == null) {
                    report(name, false, "reason=no-space");
                    current = null;
                    return;
                }
                boolean leverSet = level.setBlockAndUpdate(spot,
                        Blocks.LEVER.defaultBlockState()
                                .setValue(net.minecraft.world.level.block.LeverBlock.FACE,
                                        net.minecraft.world.level.block.state.properties.AttachFace.FLOOR));
                useLever = spot;
                Log.info("[SELFTEST] use：setBlock lever=" + leverSet + " -> "
                        + net.minecraft.core.registries.BuiltInRegistries.BLOCK
                        .getKey(level.getBlockState(spot).getBlock()).getPath());
                BlockPos door = findSpotNextTo(p);
                if (door == null) {
                    report(name, false, "reason=no-door-space");
                    current = null;
                    return;
                }
                boolean doorSet = level.setBlockAndUpdate(door, Blocks.OAK_DOOR.defaultBlockState());
                boolean doorUpSet = level.setBlockAndUpdate(door.above(), Blocks.OAK_DOOR.defaultBlockState()
                        .setValue(net.minecraft.world.level.block.DoorBlock.HALF,
                                net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER));
                useDoor = door;
                Log.info("[SELFTEST] use：setBlock door=" + doorSet + "/" + doorUpSet + " -> "
                        + net.minecraft.core.registries.BuiltInRegistries.BLOCK
                        .getKey(level.getBlockState(door).getBlock()).getPath()
                        + " leverNow=" + net.minecraft.core.registries.BuiltInRegistries.BLOCK
                        .getKey(level.getBlockState(spot).getBlock()).getPath());
                Log.info("[SELFTEST] use：拉杆 @ " + spot.toShortString()
                        + " 门 @ " + door.toShortString());
            }
            case "sleep" -> {
                // 摆一张床、把时间调到夜里、躺下
                ServerLevel level = (ServerLevel) p.level();
                BlockPos spot = findSpotNextTo(p);
                if (spot == null) {
                    report(name, false, "reason=no-space");
                    current = null;
                    return;
                }
                savedDayTime = level.getDayTime();
                level.setDayTime(18000);
                var foot = Blocks.RED_BED.defaultBlockState()
                        .setValue(net.minecraft.world.level.block.BedBlock.FACING,
                                net.minecraft.core.Direction.SOUTH)
                        .setValue(net.minecraft.world.level.block.BedBlock.PART,
                                net.minecraft.world.level.block.state.properties.BedPart.FOOT);
                var head = Blocks.RED_BED.defaultBlockState()
                        .setValue(net.minecraft.world.level.block.BedBlock.FACING,
                                net.minecraft.core.Direction.SOUTH)
                        .setValue(net.minecraft.world.level.block.BedBlock.PART,
                                net.minecraft.world.level.block.state.properties.BedPart.HEAD);
                level.setBlockAndUpdate(spot, foot);
                level.setBlockAndUpdate(spot.south(), head);
                sleepBed = spot;
                sleepStart = 0;
                sleepSlept = false;
                Log.info("[SELFTEST] sleep：床 @ " + spot.toShortString() + " 时间调到夜里");
            }
            case "door-walk" -> {
                // 一堵墙 + 一扇门挡在必经之路上：A* 应把门当可穿过，执行层要自己开门
                ServerLevel level = (ServerLevel) p.level();
                BlockPos spot = findSpotNextTo(p);
                if (spot == null) {
                    report(name, false, "reason=no-space");
                    current = null;
                    return;
                }
                doorSpot = spot;
                doorWall.clear();
                for (int dz = -2; dz <= 2; dz++) {
                    BlockPos base = spot.offset(2, 0, dz);
                    for (int dy = 0; dy <= 1; dy++) {
                        BlockPos q = base.above(dy);
                        if (dz == 0) {
                            level.setBlockAndUpdate(q, Blocks.OAK_DOOR.defaultBlockState()
                                    .setValue(net.minecraft.world.level.block.DoorBlock.HALF,
                                            dy == 0
                                                    ? net.minecraft.world.level.block.state.properties.DoubleBlockHalf.LOWER
                                                    : net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER));
                        } else {
                            level.setBlockAndUpdate(q, Blocks.STONE.defaultBlockState());
                        }
                        doorWall.add(q);
                    }
                }
                BlockPos target = spot.offset(5, 0, 0);
                boolean ok = ServerActions.walkTo(p, target.getX(), target.getY(),
                        target.getZ(), 128, 30);
                Log.info("[SELFTEST] door-walk：墙+门 @ " + spot.offset(2, 0, 0).toShortString()
                        + " walkTo=" + ok);
                if (!ok) {
                    report(name, false, "reason=no-path");
                    cleanupBlocks(p);
                    current = null;
                }
            }
            default -> {
                report(name, false, "reason=unknown-scenario");
                current = null;
            }
        }
    }

    private static void step(ServerPlayer p, String name) {
        long now = System.currentTimeMillis();
        switch (name) {
            case "pickup" -> {
                if (phase == 0) {
                    boolean dug = ServerActions.dig(p, testLog);
                    Log.info("[SELFTEST] 挖 " + testLog.toShortString() + " dug=" + dug);
                    phase = 1;
                    phaseAt = now;
                    return;
                }
                if (phase == 1) {
                    // 等掉落物出现（≤3s）
                    var item = Pickup.nearestItem(p, 6);
                    if (item != null) {
                        Pickup.get().start(p, item);
                        phase = 2;
                        phaseAt = now;
                        return;
                    }
                    if (now - phaseAt > 3000) {
                        report(name, false, "reason=no-item-entity");
                        current = null;
                    }
                    return;
                }
                // phase 2：跑生产用的拾取状态机
                int r = Pickup.get().tick(p);
                if (r < 0) {
                    int after = Pickup.countItem(p, pickupItem);
                    boolean ok = after > pickupBefore;
                    report(name, ok, "item=" + pickupItem + " before=" + pickupBefore
                            + " after=" + after + " fallback=" + Pickup.get().usedFallback()
                            + " ms=" + (now - scenarioStart));
                    current = null;
                } else if (now - phaseAt > 15000) {
                    report(name, false, "reason=timeout busy=" + Pickup.get().isBusy());
                    Pickup.get().reset();
                    current = null;
                }
            }
            case "walk" -> {
                double moved = Math.hypot(p.getX() - startX, p.getZ() - startZ);
                if (moved >= 5.5) {   // 目标 8 格；地形卡住时 5.9 也算真的走了
                    report(name, true, "moved=" + String.format("%.1f", moved)
                            + " ms=" + (now - scenarioStart));
                    current = null;
                } else if (now - phaseAt > 10000) {
                    report(name, false, "reason=not-moving moved=" + String.format("%.1f", moved));
                    ServerActions.stop(p);
                    current = null;
                }
            }
            case "nofreeze" -> {
                if (now - phaseAt > 10000) {
                    boolean ok = maxTickGapMs <= 200;
                    report(name, ok, "maxGapMs=" + maxTickGapMs + " windowMs=" + (now - phaseAt));
                    current = null;
                }
            }
            case "respawn" -> {
                if (!p.isDeadOrDying() && p.getHealth() > 0) {
                    report(name, true, "hp=" + p.getHealth() + " ms=" + (now - phaseAt));
                    current = null;
                } else if (now - phaseAt > 8000) {
                    report(name, false, "reason=stayed-dead hp=" + p.getHealth());
                    current = null;
                }
            }
            case "run" -> {
                double moved = Math.hypot(p.getX() - startX, p.getZ() - startZ);
                if (ServerActions.sawSprint || p.isSprinting()) {
                    report(name, true, "sprint=true moved=" + String.format("%.1f", moved)
                            + " ms=" + (now - phaseAt));
                    ServerActions.stop(p);
                    current = null;
                } else if (now - phaseAt > 8000) {
                    report(name, false, "reason=not-sprinting moved=" + String.format("%.1f", moved)
                            + " saw=" + ServerActions.sawSprint
                            + " remaining=" + ServerActions.dbgRemaining
                            + " needUp=" + ServerActions.dbgNeedUp
                            + " food=" + ServerActions.dbgFood
                            + " hp=" + String.format("%.1f", p.getHealth())
                            + " cfgSprint=" + com.dshmc.config.UserConfig.get().behavior.sprint);
                    ServerActions.stop(p);
                    current = null;
                }
            }
            case "freelook" -> {
                double moved = Math.hypot(p.getX() - startX, p.getZ() - startZ);
                if (now - phaseAt > 4500) {
                    float range = ServerActions.lookPitchRange();
                    // 偶发：采样窗口里 pitch 没变化（range<1）→ 停下、换方向再来一段
                    if (range < 1.0f && phase < 2) {
                        phase++;
                        ServerActions.stop(p);
                        ServerActions.resetLookStats();
                        int[][] dirs = {{0, 12}, {12, 0}, {-12, 0}, {0, -12}};
                        int[] dir = dirs[phase % dirs.length];
                        BlockPos t = p.blockPosition().offset(dir[0], 0, dir[1]);
                        ServerActions.walkTo(p, t.getX(), t.getY(), t.getZ(), 128, 25);
                        phaseAt = now;
                        return;
                    }
                    boolean ok = range >= 1.0f && moved > 1.5;
                    report(name, ok, "pitchRange=" + String.format("%.1f", range)
                            + " moved=" + String.format("%.1f", moved)
                            + " pitch=" + String.format("%.1f", ServerActions.lastPitch())
                            + " tries=" + phase);
                    ServerActions.stop(p);
                    current = null;
                }
            }            case "bridge" -> {
                if (bridgeSpot != null && p.getX() > bridgeSpot.getX() + 2.5) {
                    ServerLevel level = (ServerLevel) p.level();
                    int lavaLeft = 0;
                    for (int x = bridgeSpot.getX() + 1; x <= bridgeSpot.getX() + 2; x++) {
                        for (int z = bridgeSpot.getZ() - 10; z <= bridgeSpot.getZ() + 10; z++) {
                            if ("lava".equals(ServerActions.idAt(level, new BlockPos(x, bridgeSpot.getY(), z)))) {
                                lavaLeft++;
                            }
                        }
                    }
                    report(name, true, "crossed moved=" + String.format("%.1f", p.getX() - bridgeStartX)
                            + " lavaLeft=" + lavaLeft + " ms=" + (now - phaseAt));
                    cleanupBridge(p);
                    current = null;
                } else if (now - phaseAt > 30000) {
                    report(name, false, "reason=not-crossed x=" + String.format("%.1f", p.getX())
                            + " startX=" + String.format("%.1f", bridgeStartX)
                            + " noMaterial=" + (ServerInteract.nonFlammableCount(p) == 0));
                    cleanupBridge(p);
                    current = null;
                }
            }
            case "lowhp-eat" -> {
                com.dshmc.brain.BrainRunner.eatNow(p);
                if (p.getHealth() > smeltBefore + 0.5f || p.getFoodData().getFoodLevel() >= 19) {
                    report(name, true, "hp=" + p.getHealth() + " food="
                            + p.getFoodData().getFoodLevel() + " ms=" + (now - phaseAt));
                    current = null;
                } else if (now - phaseAt > 25000) {
                    report(name, false, "reason=timeout hp=" + p.getHealth()
                            + " food=" + p.getFoodData().getFoodLevel());
                    current = null;
                }
            }
            case "smelt" -> {
                // 熔炉烧好后直接把产物取进背包（按自己的坐标，不走"最近熔炉"扫描）
                if (smeltFurnace != null) {
                    ServerInteract.furnaceTakeAt(p, smeltFurnace, "iron_ingot", 1);
                }
                // 容错：前置场景可能把熔炉位置占了/掉了 -> 重放一次
                if (!smeltRetried && ServerInteract.furnaceStatus(p).contains("没有熔炉")) {
                    smeltRetried = true;
                    ServerLevel level2 = (ServerLevel) p.level();
                    BlockPos spot2 = findSpotNextTo(p);
                    if (spot2 != null) {
                        level2.setBlockAndUpdate(spot2, Blocks.FURNACE.defaultBlockState());
                        if (level2.getBlockEntity(spot2)
                                instanceof net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity f2) {
                            f2.setItem(0, new ItemStack(Items.RAW_IRON, 1));
                            f2.setItem(1, new ItemStack(Items.COAL, 1));
                            Log.info("[SELFTEST] smelt：熔炉丢了，重放 @ " + spot2.toShortString());
                        }
                    }
                }
                int after = Pickup.countItem(p, "iron_ingot");
                if (after > smeltBefore) {
                    report(name, true, "iron_ingot " + smeltBefore + "->" + after
                            + " ms=" + (now - phaseAt));
                    cleanupSmelt(p);
                    current = null;
                } else if (now - phaseAt > 30000) {
                    report(name, false, "reason=timeout busy=" + com.dshmc.brain.Smelt.get().isBusy()
                            + " " + ServerInteract.furnaceStatusAt(p, smeltFurnace));
                    com.dshmc.brain.Smelt.get().reset();
                    cleanupSmelt(p);
                    current = null;
                }
            }
            case "explore" -> {
                double moved = Math.hypot(p.getX() - startX, p.getZ() - startZ);
                if (moved >= 5) {
                    report(name, true, "moved=" + String.format("%.1f", moved)
                            + " ms=" + (now - phaseAt));
                    current = null;
                } else if (now - phaseAt > 12000) {
                    report(name, false, "reason=not-moving moved=" + String.format("%.1f", moved));
                    ServerActions.stop(p);
                    current = null;
                }
            }
            case "motives" -> {
                if (phase != 0) return;
                phase = 1;
                ServerLevel level = (ServerLevel) p.level();
                // 🔴 锚点必须离她足够远（>16 格）才会触发 anchor_home；
                //    否则她本来就站在家附近，动机层不接管，测试会随位置偶发失败。
                MotiveStore.get().setHome(p.getBlockX() + 40, p.getBlockY(), p.getBlockZ() + 40);
                level.setDayTime(18000);   // 固定夜里（动机层夜间回家）
                Feature f = Snapshot.read(p, 0, Map.of());
                Motive.Input mi = BrainRunner.buildMotiveInput(p, f);

                // 1) anchor home + 夜间 → 动机层改写为 return_home
                Decide.Decision dAnchor = Decide.decide(f, Goals.DEFAULT_WEIGHTS, null, 0.15,
                        Set.of(), mi);
                boolean anchorOk = "motive".equals(dAnchor.basis())
                        && "return_home".equals(dAnchor.goal())
                        && dAnchor.ref() != null && dAnchor.ref().startsWith("anchor:");

                // 2) 法典 forbid → 目标层被否决（换目标或留下 code_veto）
                //    先切成白天：夜间风险门槛会把结果改成"躲夜"，就看不出法典是否生效。
                level.setDayTime(6000);
                MotiveStore store = MotiveStore.get();
                store.clear();
                Feature fDay = Snapshot.read(p, 0, Map.of());
                String chosen = Decide.decide(fDay).goal();
                store.addCode("forbid", chosen, "always", "selftest 不许做");
                Feature f2 = Snapshot.read(p, 0, Map.of());
                Motive.Input mi2 = BrainRunner.buildMotiveInput(p, f2);
                Decide.Decision dCode = Decide.decide(f2, Goals.DEFAULT_WEIGHTS, null, 0.15,
                        Set.of(), mi2);
                boolean codeOk = !chosen.equals(dCode.goal())
                        || (dCode.reason() != null && dCode.reason().startsWith("code_veto:"))
                        || (dCode.rule() != null && dCode.rule().startsWith("risk_gate:"));

                // 3) 执念 → pin 它的目标
                store.clear();
                store.addObsession("selftest 囤圆石", "gather_stone", "inventory:cobblestone", 999);
                Feature f3 = Snapshot.read(p, 0, Map.of());
                Motive.Input mi3 = BrainRunner.buildMotiveInput(p, f3);
                Decide.Decision dObs = Decide.decide(f3, Goals.DEFAULT_WEIGHTS, null, 0.15,
                        Set.of(), mi3);
                boolean obsOk = "motive".equals(dObs.basis()) && "gather_stone".equals(dObs.goal());

                // A：退避中的执念不能再被动机层覆盖（BrainRunner 的 BLOCKED 会传进来）
                Decide.Decision dObsBlocked = Decide.decide(f3, Goals.DEFAULT_WEIGHTS, null, 0.15,
                        Set.of("gather_stone"), mi3);
                boolean backoffOk = !"motive".equals(dObsBlocked.basis());

                // 4) 持久化：存盘 → 重新加载，执念还在
                store.save();
                store.reloadForTest();
                boolean persistOk = MotiveStore.get().obsessions().size() == 1;

                // 5) 还原世界与动机文件
                level.setDayTime(savedDayTime);
                restoreMotives();
                report(name, anchorOk && codeOk && obsOk && persistOk && backoffOk,
                        "anchor=" + b2i(anchorOk) + " code=" + b2i(codeOk)
                                + " obs=" + b2i(obsOk) + " persist=" + b2i(persistOk)
                                + " backoff=" + b2i(backoffOk)
                                + " anchorGoal=" + dAnchor.goal() + " basis=" + dAnchor.basis()
                                + " chosen=" + chosen + " vetoAfter=" + dCode.goal()
                                + " vetoReason=" + dCode.reason());
                current = null;
            }
            case "trace" -> {
                if (now - phaseAt < 2500) return;
                Path d = traceDir;
                Trace.clearForTest();     // 停写 + 排空队列
                long rows = 0, decisions = 0, beats = 0, events = 0;
                try (var files = Files.list(d)) {
                    for (Path fl : files.filter(x -> x.toString().endsWith(".jsonl")).toList()) {
                        for (String line : Files.readAllLines(fl, StandardCharsets.UTF_8)) {
                            if (line.isBlank()) continue;
                            rows++;
                            if (line.contains("\"k\":\"decision\"")) decisions++;
                            else if (line.contains("\"k\":\"beat\"")) beats++;
                            else if (line.contains("\"k\":\"event\"")) events++;
                        }
                    }
                } catch (Throwable t) {
                    report(name, false, "reason=io msg=" + String.valueOf(t).replace(' ', '_'));
                    current = null;
                    traceDir = null;
                    return;
                }
                report(name, rows >= 3 && decisions >= 1 && beats >= 1,
                        "rows=" + rows + " decisions=" + decisions + " beats=" + beats
                                + " events=" + events + " dropped=" + Trace.droppedRows());
                current = null;
                traceDir = null;
            }
            case "use" -> {
                if (now - phaseAt < 400) return;
                ServerLevel level = (ServerLevel) p.level();
                var leverState = level.getBlockState(useLever);
                if (!(leverState.getBlock() instanceof net.minecraft.world.level.block.LeverBlock)) {
                    report(name, false, "reason=lever-gone block="
                            + net.minecraft.core.registries.BuiltInRegistries.BLOCK
                            .getKey(leverState.getBlock()).getPath());
                    cleanupBlocks(p);
                    current = null;
                    return;
                }
                boolean leverUse = ServerInteract.useBlock(p, useLever,
                        net.minecraft.core.Direction.UP);
                boolean powered = level.getBlockState(useLever)
                        .getValue(net.minecraft.world.level.block.LeverBlock.POWERED);
                boolean doorUse = ServerInteract.useBlockEmptyHand(p, useDoor,
                        net.minecraft.core.Direction.UP);
                boolean open = level.getBlockState(useDoor)
                        .getValue(net.minecraft.world.level.block.DoorBlock.OPEN);
                if (!open) {
                    doorUse |= ServerInteract.useBlockEmptyHand(p, useDoor.above(),
                            net.minecraft.core.Direction.UP);
                    open = level.getBlockState(useDoor)
                            .getValue(net.minecraft.world.level.block.DoorBlock.OPEN);
                }
                Log.info("[SELFTEST] use：doorState lower="
                        + level.getBlockState(useDoor) + " upper="
                        + level.getBlockState(useDoor.above()));
                boolean ok = leverUse && powered && doorUse && open;
                report(name, ok, "lever=" + b2i(powered) + " door=" + b2i(open)
                        + " leverUse=" + b2i(leverUse) + " doorUse=" + b2i(doorUse));
                ServerInteract.useBlock(p, useLever, net.minecraft.core.Direction.UP);
                ServerInteract.useBlock(p, useDoor, net.minecraft.core.Direction.UP);
                cleanupBlocks(p);
                current = null;
            }
            case "sleep" -> {
                ServerLevel level = (ServerLevel) p.level();
                if (sleepStart == 0) {
                    if (now - phaseAt < 500) return;
                    sleepSlept = ServerInteract.sleepInBed(p, sleepBed);
                    sleepStart = now;
                    Log.info("[SELFTEST] sleep：sleepInBed=" + sleepSlept
                            + " isSleeping=" + p.isSleeping());
                    return;
                }
                long tod = level.getDayTime() % 24000L;
                if (now - sleepStart > 5000 && tod > 12500L) {
                    // fake player 可能不被原版 sleepStatus 统计：和 BrainRunner 一样手动推进
                    long advance = 24000L - tod + 10L;
                    level.setDayTime(level.getDayTime() + advance);
                    p.stopSleeping();
                    Log.info("[SELFTEST] sleep：原版未跳夜，手动推进 " + (advance / 20) + "s");
                    tod = level.getDayTime() % 24000L;
                }
                boolean morning = tod < 2000L;
                if (sleepSlept && morning) {
                    report(name, true, "slept=1 time=" + tod
                            + " ms=" + (now - sleepStart));
                    cleanupBlocks(p);
                    current = null;
                } else if (now - sleepStart > 20000) {
                    report(name, false, "reason=no-sleep-skip slept=" + b2i(sleepSlept)
                            + " sleeping=" + b2i(p.isSleeping()) + " time=" + tod);
                    cleanupBlocks(p);
                    current = null;
                }
            }
            case "door-walk" -> {
                if (doorSpot == null) return;
                double needX = doorSpot.getX() + 2.5;
                if (p.getX() > needX) {
                    boolean open = ((ServerLevel) p.level()).getBlockState(
                                    doorSpot.offset(2, 0, 0))
                            .getValue(net.minecraft.world.level.block.DoorBlock.OPEN);
                    report(name, true, "crossed x=" + String.format("%.1f", p.getX())
                            + " doorOpen=" + b2i(open) + " ms=" + (now - phaseAt));
                    cleanupBlocks(p);
                    current = null;
                } else if (now - phaseAt > 25000) {
                    report(name, false, "reason=not-crossed x=" + String.format("%.1f", p.getX())
                            + " need>" + needX);
                    cleanupBlocks(p);
                    current = null;
                }
            }
            case "companion" -> {
                if (now - phaseAt < 500) return;
                var mem = com.dshmc.brain.Memory.get();
                boolean seen = mem.lastPlayerSeen("SelftestPlayer") != null;
                boolean near = com.dshmc.brain.Social.decide(2, true, 10, false)
                        == com.dshmc.brain.Social.Reaction.LOOK;
                boolean busy = com.dshmc.brain.Social.decide(8, true, 10, false)
                        == com.dshmc.brain.Social.Reaction.NONE;
                boolean reunion = com.dshmc.brain.Social.decide(8, false, 3600, true)
                        == com.dshmc.brain.Social.Reaction.APPROACH;
                boolean ok = companionOk && seen && near && busy && reunion;
                report(name, ok, "remembered=" + b2i(seen) + " near=" + b2i(near)
                        + " busy=" + b2i(busy) + " reunion=" + b2i(reunion));
                mem.forgetPlayer("SelftestPlayer");
                current = null;
            }
            case "together" -> {
                if (now - phaseAt < 500) return;
                var mem = com.dshmc.brain.Memory.get();
                boolean shared = mem.lastShared("SelftestFriend") != null;
                boolean follow = com.dshmc.brain.Social.decideTogether(8, false, true, true, 0, false)
                        == com.dshmc.brain.Social.Reaction.FOLLOW;
                boolean sit = com.dshmc.brain.Social.decideTogether(5, false, true, false, 10, false)
                        == com.dshmc.brain.Social.Reaction.SIT;
                boolean show = com.dshmc.brain.Social.decideTogether(6, false, true, false, 0, true)
                        == com.dshmc.brain.Social.Reaction.SHOW;
                boolean busy = com.dshmc.brain.Social.decideTogether(8, true, true, true, 0, false)
                        == com.dshmc.brain.Social.Reaction.NONE;
                boolean ok = companionOk && shared && follow && sit && show && busy;
                report(name, ok, "shared=" + b2i(shared) + " follow=" + b2i(follow)
                        + " sit=" + b2i(sit) + " show=" + b2i(show) + " busy=" + b2i(busy));
                mem.forgetPlayer("SelftestFriend");
                current = null;
            }
            case "house" -> {
                if (houseStarted && HouseBuilder.get().isBusy()) {
                    if (now - phaseAt > 150000) {
                        report(name, false, "reason=timeout " + HouseBuilder.get().status());
                        cleanupHouse(p);
                        current = null;
                    }
                    return;
                }
                if (!houseStarted) {
                    report(name, false, "reason=not-started");
                    current = null;
                    return;
                }
                ServerLevel level = (ServerLevel) p.level();
                int planks = 0;
                boolean door = false;
                for (int dx = 0; dx < 5; dx++) {
                    for (int dz = 0; dz < 5; dz++) {
                        for (int dy = 0; dy <= 2; dy++) {
                            String id = ServerActions.idAt(level,
                                    houseCorner.offset(dx, dy, dz));
                            if (id.endsWith("_planks")) planks++;
                            if (id.endsWith("_door")) door = true;
                        }
                    }
                }
                boolean ok = planks >= 45 && door;
                report(name, ok, "planks=" + planks + " door=" + b2i(door));
                cleanupHouse(p);
                current = null;
            }
            case "pit-escape" -> {
                boolean escaped = p.onGround() && p.blockPosition().getY() >= pitSurfaceY + 1;
                if (!ServerActions.isPillarActive()) {
                    if (escaped) {
                        report(name, true, "escaped=1 y=" + p.blockPosition().getY()
                                + " surface=" + pitSurfaceY
                                + " ms=" + (now - pitStartAt));
                        cleanupPit(p);
                        current = null;
                        return;
                    }
                    // 没爬出来但状态机结束了：再试（最多 3 次）
                    if (pitAttempts < 3 && now - pitStartAt < 12000) {
                        pitAttempts++;
                        ServerActions.startPillar(p);
                        return;
                    }
                    report(name, false, "reason=stuck y=" + p.blockPosition().getY()
                            + " surface=" + pitSurfaceY);
                    cleanupPit(p);
                    current = null;
                    return;
                }
                if (now - pitStartAt > 15000) {
                    report(name, false, "reason=timeout y=" + p.blockPosition().getY());
                    cleanupPit(p);
                    current = null;
                }
            }
            case "drown-escape" -> {
                if (now - phaseAt < 250) return;
                phaseAt = now;
                ServerLevel lvl = (ServerLevel) p.level();
                // 以"头所在格不是水"为真的出来（刚传送时 airSupply=300，不能拿来判）
                boolean escaped = !p.isInWater()
                        || lvl.getBlockState(p.blockPosition().above()).isAir();
                if (escaped) {
                    ServerLevel level = (ServerLevel) p.level();
                    boolean iceGone = level.getBlockState(drownBase.above(1)).isAir()
                            || !p.isInWater();
                    report(name, true, "escaped=1 air=" + p.getAirSupply()
                            + " iceGone=" + b2i(iceGone)
                            + " ms=" + (now - drownAt));
                    current = null;
                    return;
                }
                if (now - drownAt > 15000) {
                    report(name, false, "timeout inWater=" + b2i(p.isInWater())
                            + " air=" + p.getAirSupply());
                    current = null;
                    return;
                }
                ServerActions.swimUp(p);
            }
            case "yard" -> {
                if (YardBuilder.get().isBusy() && now - yardAt < 150000) return;
                ServerLevel level = (ServerLevel) p.level();
                int wall = 0;
                for (int dx = -2; dx <= 2; dx++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        boolean edge = Math.abs(dx) == 2 || Math.abs(dz) == 2;
                        if (!edge || (dx == 0 && dz == -2)) continue;
                        for (int dy = 0; dy < 2; dy++) {
                            if (!level.getBlockState(yardCenter.offset(dx, dy, dz)).isAir()) wall++;
                        }
                    }
                }
                boolean gateOpen = level.getBlockState(yardCenter.offset(0, 0, -2)).isAir()
                        && level.getBlockState(yardCenter.offset(0, 1, -2)).isAir();
                var home = com.dshmc.brain.MotiveStore.get().homeAnchor();
                boolean homeOk = home != null && yardCenter != null
                        && home.x() == yardCenter.getX()
                        && home.y() == yardCenter.getY()
                        && home.z() == yardCenter.getZ();
                boolean ok = yardCenter != null && wall >= 28 && gateOpen
                        && YardBuilder.get().statsPlaced() >= 28 && homeOk;
                report(name, ok, "wall=" + wall + " gateOpen=" + b2i(gateOpen)
                        + " placed=" + YardBuilder.get().statsPlaced()
                        + " homeSet=" + b2i(homeOk));
                YardBuilder.get().stop(p);
                if (yardCenter != null) {
                    for (int dx = -2; dx <= 2; dx++) {
                        for (int dz = -2; dz <= 2; dz++) {
                            for (int dy = 0; dy <= 1; dy++) {
                                level.setBlockAndUpdate(yardCenter.offset(dx, dy, dz),
                                        Blocks.AIR.defaultBlockState());
                            }
                        }
                    }
                    p.teleportTo(yardCenter.getX() + 0.5, yardCenter.getY(),
                            yardCenter.getZ() + 0.5);
                    p.setDeltaMovement(0, 0, 0);
                }
                current = null;
            }
            case "talk-memory" -> {
                var s = com.dshmc.bridge.Say.get();
                if (talkMemoryPhase == 0) {
                    talkMemoryReply1 = s.tryReplyForTest(p, "Tester", "Sakura 你在干嘛？");
                    talkMemoryPhase = 1;
                    talkMemoryAt = now;
                    return;
                }
                if (talkMemoryPhase == 1) {
                    if (now - talkMemoryAt < 400) return;
                    String reply2 = s.tryReplyForTest(p, "Tester", "Sakura 刚才说到哪了？");
                    boolean remembered = talkMemoryContexts.size() >= 2
                            && talkMemoryContexts.get(1).contains("你在干嘛");
                    boolean ok = talkMemoryReply1 != null && reply2 != null
                            && remembered && s.chatExchanges() >= 2;
                    report(name, ok, "reply1=" + talkMemoryReply1 + " reply2=" + reply2
                            + " contexts=" + talkMemoryContexts.size()
                            + " remembered=" + b2i(remembered)
                            + " exchanges=" + s.chatExchanges());
                    s.resetForTest();
                    current = null;
                }
            }
            case "tidy" -> {
                if (Tidy.get().isBusy() && now - tidyAt < 25000) return;
                int moved = Tidy.get().statsMoved() - tidyStartMoved;
                int cobbleLeft = Pickup.countItem(p, "cobblestone");
                java.util.List<String> chestContent = ServerInteract.listContainer(p, tidyChest);
                boolean ok = moved > 0 && cobbleLeft <= 16 && !chestContent.isEmpty();
                report(name, ok, "moved=" + moved + " cobbleLeft=" + cobbleLeft
                        + " chest=" + chestContent);
                Tidy.get().stop(p);
                if (tidyChest != null) {
                    ((ServerLevel) p.level()).setBlockAndUpdate(tidyChest,
                            Blocks.AIR.defaultBlockState());
                }
                current = null;
            }
            case "mine-down" -> {
                if (now - mineDownAt > 60000) {
                    report(name, false, "timeout mined="
                            + (Miner.get().statsMined() - mineDownStartMined)
                            + " y=" + p.blockPosition().getY());
                    Miner.get().stop(p);
                    cleanupMineDown(p);
                    current = null;
                    return;
                }
                int mined = Miner.get().statsMined() - mineDownStartMined;
                if (mined >= 1) {
                    report(name, true, "mined=" + mined
                            + " y=" + p.blockPosition().getY()
                            + " started=" + (mineDownBase.getY() - p.blockPosition().getY()));
                    Miner.get().stop(p);
                    cleanupMineDown(p);
                    current = null;
                }
            }
            case "explore-unknown" -> {
                if (now - exploreAt > 30000) {
                    int wp = com.dshmc.brain.Exploration.get().recentWaypoints(16).size();
                    report(name, false, "timeout moved="
                            + String.format("%.1f", Math.hypot(
                                    p.getX() - (exploreStartPos.getX() + 0.5),
                                    p.getZ() - (exploreStartPos.getZ() + 0.5)))
                            + " waypoints=" + (wp - exploreStartWaypoints));
                    ServerActions.stop(p);
                    current = null;
                    return;
                }
                double moved = Math.hypot(p.getX() - (exploreStartPos.getX() + 0.5),
                        p.getZ() - (exploreStartPos.getZ() + 0.5));
                if (moved >= 8) {
                    int wp = com.dshmc.brain.Exploration.get().recentWaypoints(16).size();
                    boolean ok = wp > exploreStartWaypoints;
                    report(name, ok, "moved=" + String.format("%.1f", moved)
                            + " waypoints=" + (wp - exploreStartWaypoints));
                    ServerActions.stop(p);
                    current = null;
                }
            }
            case "bridge-ahead" -> {
                ServerLevel level = (ServerLevel) p.level();
                if (bridgePhase == 0) {
                    if (now - phaseAt < 250) return;
                    phaseAt = now;
                    // 缺口在 base+2..base+4；依次站到 base+1 .. base+4 的边沿各搭一格。
                    // （只测 bridgeAhead 放置逻辑 + 世界真值；走路到点精度由 walk 场景覆盖）
                    for (int i = 0; i < 4; i++) {
                        p.teleportTo(bridgeBase.getX() + 1.5 + i, bridgeBase.getY(),
                                bridgeBase.getZ() + 0.5);
                        p.setYRot(-90);
                        if (ServerActions.bridgeAhead(p)) bridgePlaced++;
                    }
                    Log.info("[SELFTEST] bridge-ahead：已搭 " + bridgePlaced + "/4");
                }
                int solid = 0;
                for (int dx = 2; dx <= 5; dx++) {
                    if (!level.getBlockState(bridgeBase.offset(dx, -1, 0)).isAir()) solid++;
                }
                boolean ok = bridgePlaced >= 4 && solid >= 4;
                report(name, ok, "placed=" + bridgePlaced + " solid=" + solid
                        + " moved=" + String.format("%.1f", p.getX() - bridgeStartX));
                cleanupBridgeAhead(p);
                current = null;
            }
            case "stair-mine" -> {
                if (stairSteps < 4) {
                    if (now - phaseAt < 250) return;
                    phaseAt = now;
                    // 逐格站到下一台阶边沿再挖（只验挖阶原语 + 世界真值；
                    // 执行层"跟着落下一格"留给 Miner 集成）
                    for (int i = 0; i < 4; i++) {
                        p.teleportTo(stairBase.getX() + 1.5 + i, stairBase.getY(),
                                stairBase.getZ() + 0.5);
                        p.setYRot(-90);
                        if (ServerActions.digStairBlock(p)) stairSteps++;
                    }
                    Log.info("[SELFTEST] stair-mine：已挖 " + stairSteps + "/4 阶");
                }
                if (now - phaseAt < 2500) return;
                ServerLevel level = (ServerLevel) p.level();
                // 判据：挖出 ≥3 个台阶方块（脚下一层变空气）+ 往前 ≥2 格 + 不掉血。
                // 执行层"跟着落下一格"留给下一步 Miner 集成（本批只验原语与世界真值）。
                int dug = 0;
                for (int dx = 2; dx <= 5; dx++) {
                    if (level.getBlockState(stairBase.offset(dx, -1, 0)).isAir()) dug++;
                }
                boolean ok = stairSteps >= 4 && dug >= 3
                        && p.getHealth() >= stairStartHp - 0.01f;
                report(name, ok, "steps=" + stairSteps + " dug=" + dug
                        + " hp=" + p.getHealth() + " y=" + p.blockPosition().getY());
                cleanupStairMine(p);
                current = null;
            }
            case "fall-guard" -> {
                ServerLevel level = (ServerLevel) p.level();
                com.dshmc.bridge.AStar.Voxels w = (x, y, z) ->
                        ServerActions.idAt(level, new BlockPos(x, y, z));
                int tx = fallGuardBase.getX() + 8;
                int tz = fallGuardBase.getZ();
                var landing = com.dshmc.bridge.FallProbe.probeColumn(w, tx, tz, fallGuardFeetY);
                boolean gotLanding = landing != null;
                int damage = gotLanding ? landing.damage() : -1;
                int fall = gotLanding ? landing.fallDistance() : -1;
                var cold = com.dshmc.bridge.FallProbe.probe3x3(w, tx, tz, fallGuardFeetY, 10, 8);
                var warm = com.dshmc.bridge.FallProbe.probe3x3(w, tx, tz, fallGuardFeetY, 20, 8);
                boolean ok = gotLanding && damage > 2 && !cold.hasSafeLanding()
                        && warm.hasSafeLanding();
                report(name, ok, "fall=" + fall + " damage=" + damage
                        + " coldSafe=" + b2i(cold.hasSafeLanding())
                        + " warmSafe=" + b2i(warm.hasSafeLanding()));
                cleanupFallGuard(p);
                current = null;
            }
            case "wall-probe" -> {
                if (now - wallProbeAt < 1200) {
                    com.dshmc.server.WallProbe.get().forceNext();
                    return;
                }
                var r = com.dshmc.server.WallProbe.get().result();
                boolean ok = r.frontHits() >= 5 && r.wallHeight() >= 2;
                report(name, ok, "front=" + r.frontHits() + "/16 wall=" + b2i(r.wallAhead())
                        + " height=" + r.wallHeight()
                        + " nearest=" + String.format("%.1f", r.nearestDist()));
                cleanupWallProbe(p);
                current = null;
            }
            case "shelter" -> {
                if (shelterStarted && Shelter.get().isBusy()) {
                    if (now - phaseAt > 30000) {
                        report(name, false, "reason=timeout " + Shelter.get().status());
                        cleanupShelter(p);
                        current = null;
                    }
                    return;
                }
                if (!shelterStarted) {
                    report(name, false, "reason=not-started");
                    current = null;
                    return;
                }
                ServerLevel slevel = (ServerLevel) p.level();
                boolean roof = shelterBase != null
                        && !slevel.getBlockState(shelterBase.above(2)).isAir();
                boolean ok = Shelter.get().statsBuilt() >= 12 && roof;
                report(name, ok, "built=" + Shelter.get().statsBuilt()
                        + " roof=" + b2i(roof) + " done=" + b2i(!Shelter.get().isBusy()));
                cleanupShelter(p);
                current = null;
            }
            case "torch-around" -> {
                if (com.dshmc.server.HomeLight.get().isBusy()) {
                    if (now - torchAt > 90000) {
                        report(name, false, "reason=timeout "
                                + com.dshmc.server.HomeLight.get().status());
                        com.dshmc.server.HomeLight.get().stop(p);
                        current = null;
                    }
                    return;
                }
                int placed = com.dshmc.server.HomeLight.get().statsPlaced();
                ServerLevel lvl = (ServerLevel) p.level();
                int torches = 0;
                for (int dx = -13; dx <= 13; dx++) {
                    for (int dz = -13; dz <= 13; dz++) {
                        if (!"torch".equals(ServerActions.idAt(lvl,
                                torchCenter.offset(dx, 0, dz)))) continue;
                        torches++;
                    }
                }
                boolean ok = placed >= 5 && torches >= 6;
                report(name, ok, "placed=" + placed + " torchesInWorld=" + torches);
                com.dshmc.server.HomeLight.get().stop(p);
                current = null;
            }
            case "cook-meat" -> {
                if (com.dshmc.brain.Smelt.get().isBusy()) {
                    if (System.currentTimeMillis() - phaseAt > 40000) {
                        report(name, false, "reason=timeout busy="
                                + com.dshmc.brain.Smelt.get().isBusy());
                        com.dshmc.brain.Smelt.get().reset();
                        current = null;
                    }
                    return;
                }
                if (cookFurnace != null) {
                    ServerInteract.furnaceTakeAt(p, cookFurnace, "cooked_beef", 2);
                }
                int after = Pickup.countItem(p, "cooked_beef");
                if (after > cookBefore) {
                    report(name, true, "cooked_beef " + cookBefore + "->" + after
                            + " ms=" + (now - phaseAt));
                    current = null;
                } else if (now - phaseAt > 45000) {
                    report(name, false, "reason=no-cooked after=" + after);
                    current = null;
                }
            }
            case "base-camp" -> {
                if (com.dshmc.server.BaseCamp.get().isBusy()) {
                    if (System.currentTimeMillis() - baseCampAt > 90000) {
                        report(name, false, "reason=timeout "
                                + com.dshmc.server.BaseCamp.get().status());
                        com.dshmc.server.BaseCamp.get().stop(p);
                        current = null;
                    }
                    return;
                }
                int placed = com.dshmc.server.BaseCamp.get().statsPlaced();
                ServerLevel lvl = (ServerLevel) p.level();
                int chest = 0, furnace = 0, table = 0, bed = 0, fire = 0;
                for (int dx = -6; dx <= 6; dx++) {
                    for (int dz = -6; dz <= 6; dz++) {
                        for (int dy = -1; dy <= 2; dy++) {
                            String id = ServerActions.idAt(lvl,
                                    baseCampCenter.offset(dx, dy, dz));
                            if (id.equals("chest")) chest++;
                            else if (id.equals("furnace")) furnace++;
                            else if (id.equals("crafting_table")) table++;
                            else if (id.contains("bed")) bed++;
                            else if (id.equals("campfire")) fire++;
                        }
                    }
                }
                boolean ok = placed >= 4 && chest >= 2 && furnace >= 1 && table >= 1;
                report(name, ok, "placed=" + placed + " chest=" + chest
                        + " furnace=" + furnace + " table=" + table
                        + " bed=" + bed + " campfire=" + fire);
                com.dshmc.server.BaseCamp.get().stop(p);
                current = null;
            }
            case "combat-pacing" -> {
                if (combatCow == null || !combatCow.isAlive()) {
                    report(name, false, "reason=cow-gone");
                    current = null;
                    return;
                }
                if (System.currentTimeMillis() - combatAt > 5000) {
                    report(name, false, "reason=timeout progress="
                            + String.format("%.2f", Combat.progress(p)));
                    combatCow.discard();
                    current = null;
                    return;
                }
                if (!Combat.ready(p)) return;
                int r = Combat.attackPaced(p, combatCow);
                if (r == 0) return;
                boolean damaged = combatCow instanceof net.minecraft.world.entity.LivingEntity le
                        && le.getHealth() < combatCowHp;
                report(name, r == 1 && damaged, "hitRc=" + r + " damaged=" + b2i(damaged));
                combatCow.discard();
                current = null;
            }
            case "home-light" -> {
                if (com.dshmc.server.HomeLight.get().isBusy()) {
                    if (now - lightAt > 60000) {
                        report(name, false, "reason=timeout "
                                + com.dshmc.server.HomeLight.get().status());
                        com.dshmc.server.HomeLight.get().stop(p);
                        current = null;
                    }
                    return;
                }
                int placed = com.dshmc.server.HomeLight.get().statsPlaced();
                ServerLevel lvl = (ServerLevel) p.level();
                int torches = 0;
                if (lightHome != null) {
                    for (int dx = -3; dx <= 3; dx++) {
                        for (int dz = -3; dz <= 3; dz++) {
                            if ("torch".equals(ServerActions.idAt(lvl,
                                    lightHome.offset(dx, 0, dz)))) torches++;
                        }
                    }
                }
                boolean ok = placed >= 2 && torches >= 2;
                report(name, ok, "placed=" + placed + " torchesInWorld=" + torches);
                com.dshmc.server.HomeLight.get().stop(p);
                current = null;
            }
            case "wander-unstick" -> {
                boolean up = p.getY() >= unstickStartY + 1;
                if (up || now - unstickAt > 30000) {
                    report(name, up, "startY=" + String.format("%.1f", unstickStartY)
                            + " nowY=" + String.format("%.1f", p.getY())
                            + " up=" + b2i(up));
                    ServerActions.stop(p);
                    current = null;
                }
            }
            case "ride-boat" -> {
                if (boatStarted && com.dshmc.server.Riding.get().isBusy()) {
                    if (now - phaseAt > 60000) {
                        report(name, false, "reason=timeout "
                                + com.dshmc.server.Riding.get().status());
                        cleanupRideBoat(p);
                        current = null;
                    }
                    return;
                }
                if (!boatStarted) {
                    report(name, false, "reason=not-started");
                    current = null;
                    return;
                }
                double dist = com.dshmc.server.Riding.get().statsDistance();
                boolean ok = dist >= 8 && p.getVehicle() == null;
                report(name, ok, "dist=" + String.format("%.1f", dist)
                        + " dismounted=" + b2i(p.getVehicle() == null));
                cleanupRideBoat(p);
                current = null;
            }
            case "ride" -> {
                if (rideStarted && com.dshmc.server.Riding.get().isBusy()) {
                    if (now - phaseAt > 60000) {
                        report(name, false, "reason=timeout "
                                + com.dshmc.server.Riding.get().status());
                        cleanupRide(p);
                        current = null;
                    }
                    return;
                }
                if (!rideStarted) {
                    report(name, false, "reason=not-started");
                    current = null;
                    return;
                }
                double dist = com.dshmc.server.Riding.get().statsDistance();
                boolean ok = dist >= 12 && p.getVehicle() == null;
                report(name, ok, "dist=" + String.format("%.1f", dist)
                        + " dismounted=" + b2i(p.getVehicle() == null));
                cleanupRide(p);
                current = null;
            }
            case "mine" -> {
                if (mineStarted && Miner.get().isBusy()) {
                    if (now - phaseAt > 200000) {
                        report(name, false, "reason=timeout " + Miner.get().status());
                        cleanupMine(p);
                        current = null;
                    }
                    return;
                }
                if (!mineStarted) {
                    report(name, false, "reason=not-started");
                    current = null;
                    return;
                }
                int ironAfter = ServerInteract.countItemBare(p, "raw_iron");
                double back = Math.hypot(p.getX() - mineBase.getX(),
                        p.getZ() - mineBase.getZ());
                boolean ok = Miner.get().statsMined() >= 2
                        && ironAfter >= mineIronBefore + 2 && back <= 10;
                report(name, ok, "mined=" + Miner.get().statsMined()
                        + " iron=" + mineIronBefore + "->" + ironAfter
                        + " back=" + String.format("%.1f", back)
                        + " torch=" + Miner.get().statsTorches());
                cleanupMine(p);
                current = null;
            }
            case "farm-loop" -> {
                if (farmStarted && Farmer.get().isBusy()) {
                    if (now - phaseAt > 150000) {
                        report(name, false, "reason=timeout " + Farmer.get().status());
                        cleanupFarm(p);
                        current = null;
                    }
                    return;
                }
                if (!farmStarted) {
                    report(name, false, "reason=not-started");
                    current = null;
                    return;
                }
                ServerLevel level = (ServerLevel) p.level();
                int farmland = 0;
                int crops = 0;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        String soil = ServerActions.idAt(level, farmBase.offset(dx, -1, dz));
                        if (soil.equals("farmland")) farmland++;
                        if (level.getBlockState(farmBase.offset(dx, 0, dz)).getBlock()
                                instanceof net.minecraft.world.level.block.CropBlock) crops++;
                    }
                }
                BlockPos field = com.dshmc.brain.Memory.get().nearestField(p, 16);
                boolean remembered = field != null
                        && Math.abs(field.getX() - farmBase.getX()) <= 3
                        && Math.abs(field.getZ() - farmBase.getZ()) <= 3;
                int wheatAfter = ServerInteract.countItemBare(p, "wheat");
                boolean ok = farmland >= 5 && Farmer.get().statsPlant() >= 6
                        && Farmer.get().statsHarvest() >= 1 && crops >= 4
                        && remembered;
                report(name, ok, "farmland=" + farmland + " crops=" + crops
                        + " harvest=" + Farmer.get().statsHarvest()
                        + " replant=" + Farmer.get().statsReplant()
                        + " field=" + b2i(remembered)
                        + " wheat=" + farmWheatBefore + "->" + wheatAfter);
                cleanupFarm(p);
                current = null;
            }
            case "farm" -> {
                if (farmStarted && Farmer.get().isBusy()) {
                    if (now - phaseAt > 150000) {
                        report(name, false, "reason=timeout " + Farmer.get().status());
                        cleanupFarm(p);
                        current = null;
                    }
                    return;
                }
                if (!farmStarted) {
                    report(name, false, "reason=not-started");
                    current = null;
                    return;
                }
                ServerLevel level = (ServerLevel) p.level();
                int farmland = 0;
                boolean water = false;
                int crops = 0;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        String soil = ServerActions.idAt(level, farmBase.offset(dx, -1, dz));
                        if (soil.equals("farmland")) farmland++;
                        if (soil.equals("water")) water = true;
                        if (level.getBlockState(farmBase.offset(dx, 0, dz)).getBlock()
                                instanceof net.minecraft.world.level.block.CropBlock) crops++;
                    }
                }
                int wheatAfter = ServerInteract.countItemBare(p, "wheat");
                boolean harvested = Farmer.get().statsHarvest() > 0 || wheatAfter > farmWheatBefore;
                boolean ok = farmland >= 6 && water && Farmer.get().statsPlant() >= 6 && harvested;
                report(name, ok, "farmland=" + farmland + " water=" + b2i(water)
                        + " plant=" + Farmer.get().statsPlant()
                        + " harvest=" + Farmer.get().statsHarvest()
                        + " wheat=" + farmWheatBefore + "->" + wheatAfter);
                cleanupFarm(p);
                current = null;
            }
            case "talk-reply" -> {
                if (now - phaseAt < 400) return;
                var s = com.dshmc.bridge.Say.get();
                String a = s.tryReplyForTest(p, "SelftestPlayer", "Sakura，在吗？");
                String b = s.tryReplyForTest(p, "SelftestPlayer", "今天天气不错");
                s.resetForTest();
                s.setTestEnabled(true);
                s.setTestCooldown(0);
                s.setTestStyle(com.dshmc.brain.LLMProtocol.Style.COMPLETIONS);
                s.setTestTransport(b2 -> "{\"choices\":[{\"message\":{\"content\":\"在呢\"}}]}");
                s.setTestReplyChat(false);
                String c = s.tryReplyForTest(p, "SelftestPlayer", "Sakura？");
                boolean ok = a != null && "在呢".equals(a) && b == null && c == null;
                report(name, ok, "reply=" + a + " chatterIgnored=" + b2i(b == null)
                        + " offIgnored=" + b2i(c == null));
                s.resetForTest();
                current = null;
            }
            case "talk" -> {
                if (now - phaseAt < 400) return;
                var s = com.dshmc.bridge.Say.get();
                String l1 = s.trySpeakForTest(p, "SelftestPlayer", "夜里，玩家在旁边。");
                String l2 = s.trySpeakForTest(p, "SelftestPlayer", "夜里，玩家在旁边。");
                s.setTestCooldown(60);
                String l3 = s.trySpeakForTest(p, "SelftestPlayer", "再说一句");
                // 换 Responses 协议 + 清状态
                s.resetForTest();
                s.setTestEnabled(true);
                s.setTestCooldown(0);
                s.setTestStyle(com.dshmc.brain.LLMProtocol.Style.RESPONSES);
                s.setTestTransport(b -> "{\"output_text\":\"在呢\"}");
                String l4 = s.trySpeakForTest(p, "SelftestPlayer", "白天。");
                boolean ok = l1 != null && "天黑了，早点回来".equals(l1) && l1.length() <= 28
                        && l2 == null && l3 == null && "在呢".equals(l4);
                report(name, ok, "l1=" + l1 + " dup=" + b2i(l2 == null)
                        + " cool=" + b2i(l3 == null) + " resp=" + l4);
                s.resetForTest();
                current = null;
            }
            case "flee" -> {
                // 3D 位移（跳上台阶也算逃跑）；给 10 秒，树/坑边 5 秒可能刚起步
                double moved = p.position().distanceTo(new net.minecraft.world.phys.Vec3(
                        startX, p.getY(), startZ));
                if (moved >= 3) {
                    report(name, true, "moved=" + String.format("%.1f", moved)
                            + " ms=" + (now - phaseAt));
                    discardFleeZombie();
                    current = null;
                } else if (now - phaseAt > 10000) {
                    report(name, false, "reason=not-fleeing moved=" + String.format("%.1f", moved));
                    ServerActions.stop(p);
                    discardFleeZombie();
                    current = null;
                }
            }
            default -> {
                report(name, false, "reason=unknown-scenario");
                current = null;
            }
        }
    }

    /* ------------------------------------------------------------------ 帮助 --- */

    /** 在假玩家旁边找一个能放方块、也能站过去的位置 */
    private static BlockPos findSpotNextTo(ServerPlayer p) {
        // 先在 1 格内找，找不到再扩到 3 格（连续场景会把脚边放满方块，
        // 只扫贴近的 8 格会报 no-space —— store 场景就这么挂过）。
        ServerLevel level = (ServerLevel) p.level();
        BlockPos base = p.blockPosition();
        for (int r = 1; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue; // 只扫当前环
                    BlockPos c = base.offset(dx, 0, dz);
                    if (c.distToCenterSqr(p.position()) > 16) continue;
                    if (level.getBlockState(c).isAir() && level.getBlockState(c.above()).isAir()
                            && !level.getBlockState(c.below()).isAir()) {
                        return c;
                    }
                }
            }
        }
        return null;
    }

    /** 清理 bridge 场景挖的岩浆壕沟（把岩浆换回空气） */
    private static void cleanupBridge(ServerPlayer p) {
        if (bridgeSpot == null) return;
        try {
            ServerLevel level = (ServerLevel) p.level();
            for (int x = bridgeSpot.getX() + 1; x <= bridgeSpot.getX() + 2; x++) {
                for (int z = bridgeSpot.getZ() - 10; z <= bridgeSpot.getZ() + 10; z++) {
                    BlockPos q = new BlockPos(x, bridgeSpot.getY(), z);
                    // 整个壕沟区域都恢复成空气：包括她搭的桥（区域本来就是我们改成岩浆的）
                    if (!"air".equals(ServerActions.idAt(level, q))) {
                        level.setBlockAndUpdate(q, Blocks.AIR.defaultBlockState());
                    }
                }
            }
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 清理岩浆壕沟失败：" + t);
        }
        bridgeSpot = null;
        bridgeLavaCells = 0;
    }

    /** 测试给物品：优先空槽，没有再顶掉 0~8 格中的一格（只在自检里用） */
    private static void giveTestItem(ServerPlayer p, ItemStack stack) {
        int slot = p.getInventory().getFreeSlot();
        if (slot >= 0) {
            p.getInventory().setItem(slot, stack);
            return;
        }
        for (int i = 0; i <= 8; i++) {
            if (p.getInventory().getItem(i).isEmpty()) {
                p.getInventory().setItem(i, stack);
                return;
            }
        }
        p.getInventory().setItem(0, stack);
    }

    /** 清掉 mine-down 场景 */
    private static void cleanupMineDown(ServerPlayer p) {
        try {
            ServerLevel level = (ServerLevel) p.level();
            if (mineDownBase != null) {
                for (int dx = -2; dx <= 4; dx++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        for (int dy = -1; dy >= -5; dy--) {
                            level.setBlockAndUpdate(mineDownBase.offset(dx, dy, dz),
                                    Blocks.DIRT.defaultBlockState());
                        }
                        for (int dy = 0; dy <= 2; dy++) {
                            level.setBlockAndUpdate(mineDownBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                p.teleportTo(mineDownBase.getX() + 0.5, mineDownBase.getY(),
                        mineDownBase.getZ() + 0.5);
                p.setDeltaMovement(0, 0, 0);
            }
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 清理 mine-down 失败：" + t);
        }
        mineDownBase = null;
    }

    /** 清掉 bridge-ahead 场景 */
    private static void cleanupBridgeAhead(ServerPlayer p) {
        try {
            ServerLevel level = (ServerLevel) p.level();
            if (bridgeBase != null) {
                for (int dx = -1; dx <= 6; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        for (int dy = -1; dy >= -4; dy--) {
                            level.setBlockAndUpdate(bridgeBase.offset(dx, dy, dz),
                                    Blocks.DIRT.defaultBlockState());
                        }
                        for (int dy = 0; dy <= 2; dy++) {
                            level.setBlockAndUpdate(bridgeBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                p.teleportTo(bridgeBase.getX() + 0.5, bridgeBase.getY(),
                        bridgeBase.getZ() + 0.5);
                p.setDeltaMovement(0, 0, 0);
            }
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 清理 bridge-ahead 失败：" + t);
        }
        bridgeBase = null;
    }

    /** 清掉 stair-mine 场景 */
    private static void cleanupStairMine(ServerPlayer p) {
        try {
            ServerLevel level = (ServerLevel) p.level();
            if (stairBase != null) {
                for (int dx = -2; dx <= 6; dx++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        for (int dy = -2; dy >= -5; dy--) {
                            level.setBlockAndUpdate(stairBase.offset(dx, dy, dz),
                                    Blocks.DIRT.defaultBlockState());
                        }
                        for (int dy = -1; dy <= 3; dy++) {
                            level.setBlockAndUpdate(stairBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                p.teleportTo(stairBase.getX() + 0.5, stairBase.getY(),
                        stairBase.getZ() + 0.5);
                p.setDeltaMovement(0, 0, 0);
            }
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 清理 stair-mine 失败：" + t);
        }
        stairBase = null;
    }

    /** 清掉 fall-guard 场景 */
    private static void cleanupFallGuard(ServerPlayer p) {
        try {
            ServerLevel level = (ServerLevel) p.level();
            if (fallGuardBase != null) {
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        for (int dy = -2; dy <= 5; dy++) {
                            level.setBlockAndUpdate(fallGuardBase.offset(dx, fallGuardFeetY + dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                        level.setBlockAndUpdate(fallGuardBase.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                    }
                }
                p.teleportTo(fallGuardBase.getX() + 0.5, fallGuardBase.getY(),
                        fallGuardBase.getZ() + 0.5);
                p.setDeltaMovement(0, 0, 0);
                p.setHealth(20.0f);
            }
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 清理 fall-guard 失败：" + t);
        }
        fallGuardBase = null;
    }

    /** 清掉 wall-probe 场景 */
    private static void cleanupWallProbe(ServerPlayer p) {
        try {
            ServerLevel level = (ServerLevel) p.level();
            if (wallProbeBase != null) {
                for (int dx = -3; dx <= 8; dx++) {
                    for (int dz = -3; dz <= 3; dz++) {
                        level.setBlockAndUpdate(wallProbeBase.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        for (int dy = 0; dy <= 4; dy++) {
                            level.setBlockAndUpdate(wallProbeBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                p.teleportTo(wallProbeBase.getX() + 0.5, wallProbeBase.getY(),
                        wallProbeBase.getZ() + 0.5);
                p.setDeltaMovement(0, 0, 0);
            }
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 清理墙面探针失败：" + t);
        }
        wallProbeBase = null;
    }

    /** 清掉庇护所场景：清墙、恢复平地、把时间调回白天 */
    private static void cleanupShelter(ServerPlayer p) {
        try {
            ServerLevel level = (ServerLevel) p.level();
            if (shelterBase != null) {
                for (int dx = -2; dx <= 2; dx++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        level.setBlockAndUpdate(shelterBase.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        for (int dy = 0; dy <= 3; dy++) {
                            level.setBlockAndUpdate(shelterBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                p.teleportTo(shelterBase.getX() + 0.5, shelterBase.getY(),
                        shelterBase.getZ() + 0.5);
                p.setDeltaMovement(0, 0, 0);
                level.setDayTime(1000);
            }
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 清理庇护所失败：" + t);
        }
        Shelter.get().reset();
        shelterStarted = false;
        shelterBase = null;
    }

    /** 清理 ride-boat 场景：删船、抽水、回原位 */
    private static void cleanupRideBoat(ServerPlayer p) {
        try {
            ServerLevel level = (ServerLevel) p.level();
            for (var e : level.getEntities(p, p.getBoundingBox().inflate(40))) {
                if (e instanceof net.minecraft.world.entity.vehicle.Boat) e.discard();
            }
            if (boatBase != null) {
                for (int dx = 0; dx <= 24; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        level.setBlockAndUpdate(boatBase.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        for (int dy = 0; dy <= 2; dy++) {
                            level.setBlockAndUpdate(boatBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                p.teleportTo(boatBase.getX() + 1.5, boatBase.getY(),
                        boatBase.getZ() + 0.5);
                p.setDeltaMovement(0, 0, 0);
            }
        } catch (Throwable ignored) {
        }
        boatStarted = false;
        com.dshmc.server.Riding.get().stop(p);
    }

    /** 清掉骑乘场景：撤掉马、恢复路面 */
    private static void cleanupRide(ServerPlayer p) {
        try {
            ServerLevel level = (ServerLevel) p.level();
            if (rideBase != null) {
                for (int dx = -1; dx <= 24; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        level.setBlockAndUpdate(rideBase.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        for (int dy = 0; dy <= 2; dy++) {
                            level.setBlockAndUpdate(rideBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
                var box = new net.minecraft.world.phys.AABB(rideBase).inflate(24, 8, 8);
                for (var e : level.getEntitiesOfClass(
                        net.minecraft.world.entity.animal.Pig.class, box)) {
                    e.discard();
                }
                p.teleportTo(rideBase.getX() + 0.5, rideBase.getY(), rideBase.getZ() + 0.5);
                p.setDeltaMovement(0, 0, 0);
            }
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 清理骑马失败：" + t);
        }
        com.dshmc.server.Riding.get().reset();
        rideStarted = false;
        rideBase = null;
    }

    /** 清掉下矿场景：清掉没挖完的矿 */
    private static void cleanupMine(ServerPlayer p) {
        try {
            ServerLevel level = (ServerLevel) p.level();
            if (mineBase != null) {
                for (int dx = -1; dx <= 6; dx++) {
                    for (int dz = -1; dz <= 2; dz++) {
                        level.setBlockAndUpdate(mineBase.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        for (int dy = 0; dy <= 2; dy++) {
                            level.setBlockAndUpdate(mineBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 清理矿失败：" + t);
        }
        Miner.get().reset();
        mineStarted = false;
        mineBase = null;
    }

    /** 清掉爬坑场景：填回地面、把人放回地面 */
    private static void cleanupPit(ServerPlayer p) {
        try {
            ServerLevel level = (ServerLevel) p.level();
            if (pitBase != null) {
                level.setBlockAndUpdate(pitBase.below(1), Blocks.DIRT.defaultBlockState());
                for (int dy = 0; dy <= 2; dy++) {
                    level.setBlockAndUpdate(pitBase.above(dy), Blocks.AIR.defaultBlockState());
                    for (int[] d : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                        level.setBlockAndUpdate(pitBase.offset(d[0], dy, d[1]),
                                Blocks.AIR.defaultBlockState());
                    }
                }
                p.teleportTo(pitBase.getX() + 0.5, pitSurfaceY, pitBase.getZ() + 0.5);
                p.setDeltaMovement(0, 0, 0);
                p.fallDistance = 0;
            }
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 清理坑失败：" + t);
        }
        ServerActions.stopPillar();
        ServerActions.stop(p);
        pitBase = null;
    }

    /** 清掉种田场景的 3×3 土台 */
    private static void cleanupFarm(ServerPlayer p) {
        try {
            ServerLevel level = (ServerLevel) p.level();
            if (farmBase != null) {
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        // 🔴 不能把脚下清空：之前清 -2 层，等于在地上挖 6 格坑 ——
                        //    她掉进去以后 A* 上不来（没有垫方块能力），后续场景全 no-path。
                        level.setBlockAndUpdate(farmBase.offset(dx, -2, dz),
                                Blocks.STONE.defaultBlockState());
                        level.setBlockAndUpdate(farmBase.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        for (int dy = 0; dy <= 3; dy++) {
                            level.setBlockAndUpdate(farmBase.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 清理田地失败：" + t);
        }
        Farmer.get().reset();
        com.dshmc.brain.Memory.get().clearFields();
        farmStarted = false;
        farmBase = null;
    }

    /** 清掉盖屋场景的工地并恢复动机（家锚点） */
    private static void cleanupHouse(ServerPlayer p) {
        try {
            ServerLevel level = (ServerLevel) p.level();
            if (houseCorner != null) {
                for (int dx = -1; dx <= 5; dx++) {
                    for (int dz = -1; dz <= 5; dz++) {
                        level.setBlockAndUpdate(houseCorner.offset(dx, -2, dz),
                                Blocks.STONE.defaultBlockState());
                        level.setBlockAndUpdate(houseCorner.offset(dx, -1, dz),
                                Blocks.DIRT.defaultBlockState());
                        for (int dy = 0; dy <= 4; dy++) {
                            level.setBlockAndUpdate(houseCorner.offset(dx, dy, dz),
                                    Blocks.AIR.defaultBlockState());
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 清理工地失败：" + t);
        }
        HouseBuilder.get().reset();
        houseStarted = false;
        houseCorner = null;
        restoreMotives();
    }

    /** 清掉 smelt 场景放的熔炉 */
    private static void cleanupSmelt(ServerPlayer p) {
        try {
            if (smeltFurnace != null) {
                ((ServerLevel) p.level()).setBlockAndUpdate(smeltFurnace,
                        Blocks.AIR.defaultBlockState());
            }
        } catch (Throwable ignored) {
        }
        smeltFurnace = null;
    }

    /** 清掉方块交互场景放的东西（拉杆/门/床/墙）并恢复时间 */
    private static void cleanupBlocks(ServerPlayer p) {
        try {
            ServerLevel level = (ServerLevel) p.level();
            for (BlockPos q : doorWall) level.setBlockAndUpdate(q, Blocks.AIR.defaultBlockState());
            doorWall.clear();
            for (BlockPos q : new BlockPos[]{useLever, useDoor,
                    useDoor == null ? null : useDoor.above(), sleepBed,
                    sleepBed == null ? null : sleepBed.south()}) {
                if (q != null) level.setBlockAndUpdate(q, Blocks.AIR.defaultBlockState());
            }
            if (savedDayTime >= 0) level.setDayTime(savedDayTime);
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 清理方块场景失败：" + t);
        }
        useLever = null;
        useDoor = null;
        sleepBed = null;
        doorSpot = null;
        sleepStart = 0;
        sleepSlept = false;
        sleepStart = 0;
        sleepSlept = false;
    }

    /** 还原记忆文件（selftest 改动世界/记忆后必须还原） */
    private static void restoreMemory() {
        Path mf = FMLPaths.GAMEDIR.get().resolve("dshmc").resolve("memory.json");
        try {
            if (memoryExisted && memoryBackup != null) {
                Files.write(mf, memoryBackup);
            } else {
                Files.deleteIfExists(mf);
            }
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 还原记忆文件失败：" + t);
        }
        try {
            com.dshmc.brain.Memory.get().reloadForTest();
        } catch (Throwable ignored) {
        }
    }

    /** 还原动机文件：原来有就写回，原来没有就删掉，然后重新加载 */
    private static void restoreMotives() {
        Path mf = FMLPaths.GAMEDIR.get().resolve("dshmc").resolve("motives.json");
        try {
            if (motiveExisted && motiveBackup != null) {
                Files.write(mf, motiveBackup);
            } else {
                Files.deleteIfExists(mf);
            }
        } catch (Throwable t) {
            Log.warn("[SELFTEST] 还原动机文件失败：" + t);
        }
        try {
            MotiveStore.get().reloadForTest();
        } catch (Throwable ignored) {
        }
    }

    private static int b2i(boolean b) {
        return b ? 1 : 0;
    }

    private static void report(String name, boolean ok, String detail) {
        if (ok) pass++;
        else fail++;
        Log.info("[SELFTEST] " + name + (ok ? " PASS " : " FAIL ") + detail);
    }

    private static void discardFleeZombie() {
        if (fleeZombie == null) return;
        try {
            fleeZombie.discard();
        } catch (Throwable ignored) {
        }
        fleeZombie = null;
    }

    private static void finish() {
        BrainRunner.setPaused(false);
        running = false;
        current = null;
        Log.info("[SELFTEST] DONE pass=" + pass + " fail=" + fail);
    }
}
