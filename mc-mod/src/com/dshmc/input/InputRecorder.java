package com.dshmc.input;

import com.dshmc.bridge.Log;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LightLayer;
import net.neoforged.fml.loading.FMLPaths;

/**
 * 客户端「原始输入采集器」：默认关；进游戏 **F9 → 调试 → 原始输入采集** 开关即可，
 * 不需要再加 Java 启动参数（`-Ddshmc.recordInput=true` 仍保留给自动化/排障覆盖）。
 *
 * 目的：给离线训练的 MLP 收集 **真人 ← 原始输入 / 观察** 的对（behavior cloning）。
 * 每 tick 落一行 JSONL 到 `<gameDir>/dshmc/raw-input/<world>/input-<yyyyMMdd-HH>.jsonl`，
 * 由 `tools/mlp-gpu/train.py` 离线训练，导出 Java 可读的 model.json。
 *
 * 三条纪律（照抄 bridge/Trace 的做法）：
 *   1. **绝不阻塞客户端 tick**：主线程只做「读状态 + 序列化 + offer」，队列满就丢并计数；
 *   2. **IO 失败就退化**：一次 warn 后停写，不重试、不崩游戏；
 *   3. **关着就零开销**：未开启时一次 Minecraft 状态都不读。
 *
 * 线程纪律：所有 Minecraft 访问都在客户端主线程（DshMcMod 的 TickHook 里调用 tick()）；
 * 写盘在 daemon 线程。只在客户端加载（DshMcMod 是 Dist.CLIENT 订阅者）。
 *
 * schema v1（字段与 train.py 的 flatten 一一对应，改字段必须两边一起改）：
 *   {v, t, tick, dim,
 *    input:{forward,back,left,right,jump,sprint,sneak,attack,use,
 *           hotbar,hotbarKey,yawDelta,pitchDelta,impulseForward,impulseLeft},
 *    prev:{同 input},
 *    obs:{pos,rotYaw,rotPitch,vel,onGround,inWater,onFire,hp,maxHp,food,saturation,
 *         air,maxAir,inv:{total,empty,food,logs,stone,torch},
 *         blocks:{below,above,<cat>:{d,yaw}}, entities:{<cat>:{d,yaw,count}},
 *         dayTime,raining,light:{block,sky}}}
 *
 * 开关 / 调参（system property）：
 *   -Ddshmc.recordInput=true          总开关（默认 false）
 *   -Ddshmc.recordInput.interval=1    每 N tick 记一行（1..20）
 *   -Ddshmc.recordInput.blocks=20     方块扫描周期（tick，默认 20 ≈ 1s）
 *   -Ddshmc.recordInput.entities=5    实体扫描周期（tick，默认 5 ≈ 4Hz）
 */
public final class InputRecorder {

    private static final String PROP_ENABLE = "dshmc.recordInput";
    private static final String PROP_INTERVAL = "dshmc.recordInput.interval";
    private static final String PROP_BLOCKS = "dshmc.recordInput.blocks";
    private static final String PROP_ENTITIES = "dshmc.recordInput.entities";

    /** 队列容量：20 行/秒 × 约 3 分钟，足够 writer 追上；满了丢最旧的（这里丢新行并计数） */
    private static final int QUEUE_CAP = 4096;
    private static final Object WRITER_LOCK = new Object();

    /** 方块「关心类型」：只记这些类别最近的一个（否则几千个方块没法进特征） */
    private static final String[] BLOCK_CATS = {"log", "planks", "stone", "ore", "water", "lava", "station", "torch"};
    private static final String[] ENTITY_CATS = {"hostile", "player", "animal", "item"};

    private static final BlockingQueue<String> QUEUE = new ArrayBlockingQueue<>(QUEUE_CAP);
    private static final AtomicLong rows = new AtomicLong();
    private static final AtomicLong dropped = new AtomicLong();

    private static volatile boolean disabledByError = false;
    private static volatile boolean running = false;
    private static volatile String worldDir = "unknown";

    /** 主线程状态：上一次记录的输入 / 朝向 / 世界，用来算 yaw/pitch 增量和 prev */
    private static JsonObject lastInput = null;
    private static String lastWorld = null;
    private static float lastYaw = 0f;
    private static float lastPitch = 0f;
    private static long tickCounter = 0;
    private static long lastStatsAt = 0;

    /** 方块扫描缓存：每类最近方块的坐标（世界系）；-1 表示没有 */
    private static long lastBlockScanTick = -1_000_000L;
    private static final BlockPos[] blockNearest = new BlockPos[BLOCK_CATS.length];
    private static String belowId = "minecraft:air";
    private static String aboveId = "minecraft:air";

    /** 实体扫描缓存：每类最近的坐标 + 计数（位置换成坐标，避免持有实体引用） */
    private static long lastEntityScanTick = -1_000_000L;
    private static final double[] entNearestX = new double[ENTITY_CATS.length];
    private static final double[] entNearestY = new double[ENTITY_CATS.length];
    private static final double[] entNearestZ = new double[ENTITY_CATS.length];
    private static final boolean[] entHas = new boolean[ENTITY_CATS.length];
    private static final int[] entCount = new int[ENTITY_CATS.length];

    private InputRecorder() {}

    /* ------------------------------------------------------------ 开关 --- */

    /** 是否开启采集。日常由 F9 配置里的 debug.recordInput 控制；system property 只作自动化覆盖。 */
    public static boolean enabled() {
        if (disabledByError) return false;
        // 自动化/排障可用 -D 覆盖；日常用 F9 配置界面的「原始输入采集」开关。
        String prop = System.getProperty(PROP_ENABLE);
        if (prop != null) return Boolean.parseBoolean(prop);
        try {
            return com.dshmc.config.UserConfig.get().debug.recordInput;
        } catch (Throwable t) {
            return false;
        }
    }

    /** GUI / 指令开关：写回 dshmc.json，下次启动仍然生效。 */
    public static void setEnabled(boolean on) {
        try {
            var cfg = com.dshmc.config.UserConfig.get();
            cfg.debug.recordInput = on;
            cfg.markDirty();
        } catch (Throwable ignored) {
        }
        if (!on) stopped = true;
    }

    private static volatile boolean stopped = false;

    public static long rowsWritten() {
        return rows.get();
    }

    public static long droppedRows() {
        return dropped.get();
    }

    /* ------------------------------------------------------------ 主线程 --- */

    /** 由客户端 tick 调用（DshMcMod.TickHook）。任何异常都吞掉，采集不能影响游戏。 */
    public static void tick() {
        if (!enabled() || stopped) return;
        try {
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer p = mc.player;
            ClientLevel level = mc.level;
            if (p == null || level == null) {
                lastInput = null; // 回主菜单/换世界后 prev 不能串
                return;
            }
            long interval = intProp(PROP_INTERVAL, 1, 1, 20);
            tickCounter++;
            if (tickCounter % interval != 0) return;
            ensureStarted();

            String world = worldDirName(mc);
            if (!world.equals(lastWorld)) {
                lastWorld = world;
                worldDir = world;
                lastInput = null;
                lastYaw = p.getYRot();
                lastPitch = p.getXRot();
                lastBlockScanTick = -1_000_000L;
                lastEntityScanTick = -1_000_000L;
                Log.info("[INPUT] 原始输入采集 → " + root().resolve(world) + "（每 " + interval + " tick 一行）");
            }

            long tick = p.tickCount;
            // 视角增量：两次记录之间的变化，规约到 (-180, 180]
            float dYaw = wrapDegrees(p.getYRot() - lastYaw);
            float dPitch = p.getXRot() - lastPitch;
            lastYaw = p.getYRot();
            lastPitch = p.getXRot();

            JsonObject input = buildInput(mc, p, dYaw, dPitch);
            JsonObject obs = buildObs(mc, p, level, tick);
            JsonObject line = new JsonObject();
            line.addProperty("v", 1);
            line.addProperty("t", System.currentTimeMillis());
            line.addProperty("tick", tick);
            line.addProperty("dim", level.dimension().location().toString());
            line.add("input", input);
            if (lastInput != null) line.add("prev", lastInput);
            line.add("obs", obs);
            lastInput = input;

            if (!QUEUE.offer(line.toString())) dropped.incrementAndGet();

            if (tick - lastStatsAt >= 1200) {
                lastStatsAt = tick;
                Log.info("[INPUT] 已写 " + rows.get() + " 行，丢弃 " + dropped.get() + " 行 → " + worldDir);
            }
        } catch (Throwable t) {
            // 采集失败不能影响客户端；只报一次然后继续（不因此停掉整条管线）
            if (!reportedError) {
                reportedError = true;
                Log.warn("[INPUT] 采集异常（后续同类异常不再打印）：" + t);
            }
        }
    }

    private static volatile boolean reportedError = false;

    /* ------------------------------------------------------------ 输入 --- */

    private static JsonObject buildInput(Minecraft mc, LocalPlayer p, float dYaw, float dPitch) {
        JsonObject o = new JsonObject();
        o.addProperty("forward", mc.options.keyUp.isDown());
        o.addProperty("back", mc.options.keyDown.isDown());
        o.addProperty("left", mc.options.keyLeft.isDown());
        o.addProperty("right", mc.options.keyRight.isDown());
        o.addProperty("jump", mc.options.keyJump.isDown());
        o.addProperty("sprint", mc.options.keySprint.isDown());
        o.addProperty("sneak", mc.options.keyShift.isDown());
        o.addProperty("attack", mc.options.keyAttack.isDown());
        o.addProperty("use", mc.options.keyUse.isDown());
        // 选中的快捷栏槽位（0..8）就是「hotbar」这个底层控制的目标
        o.addProperty("hotbar", p.getInventory().selected);
        // 本 tick 按下的快捷栏键（-1=没按）；和 selected 分开记，方便核对「按了但没切成」
        int hotbarKey = -1;
        var keys = mc.options.keyHotbarSlots;
        for (int i = 0; i < keys.length && i < 9; i++) {
            if (keys[i].isDown()) {
                hotbarKey = i;
                break;
            }
        }
        o.addProperty("hotbarKey", hotbarKey);
        o.addProperty("yawDelta", round(dYaw, 3));
        o.addProperty("pitchDelta", round(dPitch, 3));
        // 键盘之外（手柄/触摸）也走同一组 Input 冲量；纯键盘时等于 ±1
        o.addProperty("impulseForward", round(p.input.forwardImpulse, 3));
        o.addProperty("impulseLeft", round(p.input.leftImpulse, 3));
        return o;
    }

    /* ------------------------------------------------------------ 观察 --- */

    private static JsonObject buildObs(Minecraft mc, LocalPlayer p, ClientLevel level, long tick) {
        JsonObject obs = new JsonObject();

        // ── 本体 ──
        JsonArray pos = new JsonArray();
        pos.add(round(p.getX(), 3));
        pos.add(round(p.getY(), 3));
        pos.add(round(p.getZ(), 3));
        obs.add("pos", pos);
        obs.addProperty("rotYaw", round(p.getYRot(), 3));
        obs.addProperty("rotPitch", round(p.getXRot(), 3));
        var v = p.getDeltaMovement();
        JsonArray vel = new JsonArray();
        vel.add(round(v.x, 4));
        vel.add(round(v.y, 4));
        vel.add(round(v.z, 4));
        obs.add("vel", vel);
        obs.addProperty("onGround", p.onGround());
        obs.addProperty("inWater", p.isInWater());
        obs.addProperty("onFire", p.isOnFire());
        obs.addProperty("hp", round(p.getHealth(), 2));
        obs.addProperty("maxHp", round(p.getMaxHealth(), 2));
        obs.addProperty("food", p.getFoodData().getFoodLevel());
        obs.addProperty("saturation", round(p.getFoodData().getSaturationLevel(), 2));
        obs.addProperty("air", p.getAirSupply());
        obs.addProperty("maxAir", p.getMaxAirSupply());

        // ── 背包计数（41 格，含护甲/副手；只记类别，物品名不进特征）──
        JsonObject inv = new JsonObject();
        var pinv = p.getInventory();
        int total = 0;
        int empty = 0;
        int food = 0;
        int logs = 0;
        int stone = 0;
        int torch = 0;
        for (int i = 0; i < pinv.getContainerSize(); i++) {
            ItemStack s = pinv.getItem(i);
            if (s.isEmpty()) {
                empty++;
                continue;
            }
            total += s.getCount();
            String path = itemPath(s);
            if (s.has(DataComponents.FOOD)) food += s.getCount();
            if (isLog(path)) logs += s.getCount();
            else if (isStone(path)) stone += s.getCount();
            else if (isTorch(path)) torch += s.getCount();
        }
        inv.addProperty("total", total);
        inv.addProperty("empty", empty);
        inv.addProperty("food", food);
        inv.addProperty("logs", logs);
        inv.addProperty("stone", stone);
        inv.addProperty("torch", torch);
        obs.add("inv", inv);

        // ── 方块（每 1s 扫一次，缓存最近坐标；相对朝向每 tick 现算）──
        long blockPeriod = intProp(PROP_BLOCKS, 20, 1, 400);
        if (tick - lastBlockScanTick >= blockPeriod) {
            lastBlockScanTick = tick;
            scanBlocks(level, p);
        }
        JsonObject blocks = new JsonObject();
        blocks.addProperty("below", belowId);
        blocks.addProperty("above", aboveId);
        for (int c = 0; c < BLOCK_CATS.length; c++) {
            JsonObject b = new JsonObject();
            BlockPos bp = blockNearest[c];
            if (bp == null) {
                b.addProperty("d", -1.0);
                b.addProperty("yaw", 0.0);
            } else {
                double dx = bp.getX() + 0.5 - p.getX();
                double dy = bp.getY() + 0.5 - (p.getY() + 1.62);
                double dz = bp.getZ() + 0.5 - p.getZ();
                b.addProperty("d", round(Math.sqrt(dx * dx + dy * dy + dz * dz), 2));
                b.addProperty("yaw", round(relativeYaw(dx, dz, p.getYRot()), 1));
            }
            blocks.add(BLOCK_CATS[c], b);
        }
        obs.add("blocks", blocks);

        // ── 实体（每 0.25s 扫一次；同样每 tick 现算距离/相对朝向）──
        long entPeriod = intProp(PROP_ENTITIES, 5, 1, 100);
        if (tick - lastEntityScanTick >= entPeriod) {
            lastEntityScanTick = tick;
            scanEntities(level, p);
        }
        JsonObject ents = new JsonObject();
        for (int c = 0; c < ENTITY_CATS.length; c++) {
            JsonObject e = new JsonObject();
            if (entHas[c]) {
                double dx = entNearestX[c] - p.getX();
                double dy = entNearestY[c] - (p.getY() + 1.62);
                double dz = entNearestZ[c] - p.getZ();
                e.addProperty("d", round(Math.sqrt(dx * dx + dy * dy + dz * dz), 2));
                e.addProperty("yaw", round(relativeYaw(dx, dz, p.getYRot()), 1));
            } else {
                e.addProperty("d", -1.0);
                e.addProperty("yaw", 0.0);
            }
            e.addProperty("count", entCount[c]);
            ents.add(ENTITY_CATS[c], e);
        }
        obs.add("entities", ents);

        // ── 世界 ──
        obs.addProperty("dayTime", level.getDayTime() % 24000L);
        obs.addProperty("raining", level.isRaining());
        BlockPos base = p.blockPosition();
        JsonObject light = new JsonObject();
        light.addProperty("block", level.getBrightness(LightLayer.BLOCK, base));
        light.addProperty("sky", level.getBrightness(LightLayer.SKY, base));
        obs.add("light", light);

        return obs;
    }

    /** 3×3±6 范围内的关心方块：每类只留最近的一个 */
    private static void scanBlocks(ClientLevel level, LocalPlayer p) {
        BlockPos base = p.blockPosition();
        for (int i = 0; i < blockNearest.length; i++) blockNearest[i] = null;
        for (BlockPos pos : BlockPos.betweenClosed(
                base.offset(-6, -3, -6), base.offset(6, 3, 6))) {
            var bs = level.getBlockState(pos);
            if (bs.isAir()) continue;
            String path = BuiltInRegistries.BLOCK.getKey(bs.getBlock()).getPath();
            int cat = blockCategory(path);
            if (cat < 0) continue;
            double dx = pos.getX() + 0.5 - p.getX();
            double dy = pos.getY() + 0.5 - (p.getY() + 1.62);
            double dz = pos.getZ() + 0.5 - p.getZ();
            double d = dx * dx + dy * dy + dz * dz;
            BlockPos prev = blockNearest[cat];
            if (prev == null) {
                blockNearest[cat] = pos.immutable();
            } else {
                double pdx = prev.getX() + 0.5 - p.getX();
                double pdy = prev.getY() + 0.5 - (p.getY() + 1.62);
                double pdz = prev.getZ() + 0.5 - p.getZ();
                if (d < pdx * pdx + pdy * pdy + pdz * pdz) blockNearest[cat] = pos.immutable();
            }
        }
        belowId = BuiltInRegistries.BLOCK.getKey(
                level.getBlockState(base.below()).getBlock()).toString();
        aboveId = BuiltInRegistries.BLOCK.getKey(
                level.getBlockState(base.above()).getBlock()).toString();
    }

    /** 32 格内实体：按类别（敌对/玩家/动物/掉落物）计数 + 留最近位置 */
    private static void scanEntities(ClientLevel level, LocalPlayer p) {
        for (int i = 0; i < ENTITY_CATS.length; i++) {
            entHas[i] = false;
            entCount[i] = 0;
        }
        for (Entity e : level.entitiesForRendering()) {
            if (e == p) continue;
            double d = e.distanceTo(p);
            if (d > 32) continue;
            int cat;
            if (e instanceof Enemy) cat = 0;
            else if (e instanceof Player) cat = 1;
            else if (e instanceof Animal) cat = 2;
            else if (e instanceof ItemEntity) cat = 3;
            else continue;
            entCount[cat]++;
            if (!entHas[cat] || d < distToCached(cat, p)) {
                entHas[cat] = true;
                entNearestX[cat] = e.getX();
                entNearestY[cat] = e.getY();
                entNearestZ[cat] = e.getZ();
            }
        }
    }

    private static double distToCached(int cat, LocalPlayer p) {
        double dx = entNearestX[cat] - p.getX();
        double dy = entNearestY[cat] - p.getY();
        double dz = entNearestZ[cat] - p.getZ();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /* ------------------------------------------------------------ 分类 --- */

    private static int blockCategory(String path) {
        if (isLog(path)) return 0;
        if (path.endsWith("_planks")) return 1;
        if (isStone(path)) return 2;
        if (path.endsWith("_ore") || path.equals("ancient_debris")) return 3;
        if (path.equals("water")) return 4;
        if (path.equals("lava")) return 5;
        if (isStation(path)) return 6;
        if (isTorch(path)) return 7;
        return -1;
    }

    private static boolean isLog(String path) {
        return path.endsWith("_log") || path.equals("log")
                || path.endsWith("_stem") || path.equals("mushroom_stem");
    }

    private static boolean isStone(String path) {
        return path.equals("stone") || path.equals("cobblestone") || path.equals("deepslate")
                || path.equals("andesite") || path.equals("diorite") || path.equals("granite")
                || path.equals("tuff") || path.equals("calcite") || path.equals("dirt")
                || path.equals("grass_block") || path.equals("gravel") || path.equals("sand")
                || path.equals("sandstone") || path.equals("netherrack")
                || path.equals("blackstone") || path.equals("basalt")
                || path.equals("cobbled_deepslate") || path.equals("smooth_stone");
    }

    private static boolean isStation(String path) {
        return path.equals("crafting_table") || path.equals("furnace")
                || path.equals("blast_furnace") || path.equals("smoker")
                || path.equals("chest") || path.equals("barrel")
                || path.equals("anvil") || path.equals("enchanting_table")
                || path.equals("smithing_table") || path.equals("campfire");
    }

    private static boolean isTorch(String path) {
        return path.equals("torch") || path.endsWith("_torch");
    }

    private static String itemPath(ItemStack s) {
        try {
            return BuiltInRegistries.ITEM.getKey(s.getItem()).getPath();
        } catch (Throwable t) {
            return "";
        }
    }

    /* ------------------------------------------------------------ 世界名 --- */

    /** <world> 目录名：单机取存档名，联机取服务器名/IP，兜底 unknown */
    private static String worldDirName(Minecraft mc) {
        try {
            var sp = mc.getSingleplayerServer();
            if (sp != null) {
                String n = sp.getWorldData().getLevelName();
                if (n != null && !n.isBlank()) return sanitize(n);
            }
        } catch (Throwable ignored) {
        }
        try {
            var sd = mc.getCurrentServer();
            if (sd != null) {
                String n = sd.name;
                if (n == null || n.isBlank()) n = sd.ip;
                if (n != null && !n.isBlank()) return sanitize(n);
            }
        } catch (Throwable ignored) {
        }
        return "unknown";
    }

    private static String sanitize(String s) {
        String safe = s.replaceAll("[^A-Za-z0-9_.\\-]", "_");
        return safe.length() > 64 ? safe.substring(0, 64) : safe;
    }

    /* ------------------------------------------------------------ 写盘 --- */

    private static Path root() {
        return FMLPaths.GAMEDIR.get().resolve("dshmc").resolve("raw-input");
    }

    private static Path nextFile(String world) {
        LocalDateTime now = LocalDateTime.now();
        String shard = String.format("%04d%02d%02d-%02d",
                now.getYear(), now.getMonthValue(), now.getDayOfMonth(), now.getHour());
        return root().resolve(world).resolve("input-" + shard + ".jsonl");
    }

    private static void ensureStarted() {
        if (running) return;
        synchronized (WRITER_LOCK) {
            if (running) return;
            try {
                Files.createDirectories(root());
            } catch (Throwable t) {
                Log.warn("[INPUT] 目录创建失败，停写：" + t);
                disabledByError = true;
                return;
            }
            running = true;
            Thread t = new Thread(InputRecorder::writerLoop, "dshmc-raw-input-writer");
            t.setDaemon(true);
            t.start();
            Log.info("[INPUT] writer 线程已启动 → " + root());
        }
    }

    private static void writerLoop() {
        StringBuilder batch = new StringBuilder();
        while (running) {
            try {
                String line = QUEUE.poll(250, TimeUnit.MILLISECONDS);
                if (line == null) continue;
                batch.setLength(0);
                int n = 0;
                do {
                    batch.append(line).append('\n');
                    n++;
                } while (n < 400 && (line = QUEUE.poll()) != null);
                Path f = nextFile(worldDir);
                Files.createDirectories(f.getParent());
                Files.writeString(f, batch.toString(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                rows.addAndGet(n);
            } catch (InterruptedException e) {
                break;
            } catch (Throwable t) {
                Log.warn("[INPUT] 写盘失败，停止记录：" + t);
                disabledByError = true;
                break;
            }
        }
        drain();
    }

    private static void drain() {
        try {
            Path f = nextFile(worldDir);
            Files.createDirectories(f.getParent());
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = QUEUE.poll()) != null) sb.append(line).append('\n');
            if (sb.length() > 0) {
                Files.writeString(f, sb.toString(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                rows.addAndGet(sb.toString().split("\n").length);
            }
        } catch (Throwable ignored) {
        }
    }

    /* ------------------------------------------------------------ 工具 --- */

    private static int intProp(String name, int def, int min, int max) {
        try {
            int v = Integer.parseInt(System.getProperty(name, String.valueOf(def)));
            return Math.max(min, Math.min(max, v));
        } catch (Throwable t) {
            return def;
        }
    }

    private static double round(double v, int decimals) {
        double f = Math.pow(10, decimals);
        return Math.round(v * f) / f;
    }

    /** 角度规约到 (-180, 180] */
    private static float wrapDegrees(float d) {
        d = d % 360f;
        if (d > 180f) d -= 360f;
        if (d <= -180f) d += 360f;
        return d;
    }

    /** 目标相对玩家朝向的夹角（-180..180；0=正前方，与 MC yaw 约定一致） */
    private static double relativeYaw(double dx, double dz, float playerYaw) {
        double bearing = Math.toDegrees(Math.atan2(-dx, dz));
        double rel = bearing - playerYaw;
        while (rel > 180) rel -= 360;
        while (rel <= -180) rel += 360;
        return rel;
    }
}
