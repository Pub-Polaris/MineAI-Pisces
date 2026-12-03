package com.dshmc.swarm;

import com.dshmc.body.BodyAdapter;
import com.dshmc.body.BodyContract;
import com.dshmc.body.ServerObservation;
import com.dshmc.brain.Feature;
import com.dshmc.brain.Snapshot;
import com.dshmc.bridge.Log;
import com.dshmc.mlp.MlpPolicy;
import com.dshmc.mlp.RawInputPolicy;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 蜂群里单个小人的"身体 + 决策"。
 *
 * 每 1~2 秒（错峰）做一次：
 *   1. 读观察（{@link Snapshot} 的特征 + 服务端能看到的原始输入量）
 *   2. 有 MLP → 前向；labels 是底层控制名 → {@link RawInputPolicy} 解码，
 *      否则按高层动作（WANDER/GOTO/ATTACK/HUNT/FLEE/EAT）映射成控制
 *   3. 没有模型 / 推理失败 → 内置启发式（活着、别站着不动）
 *   4. 控制写进 {@link SwarmPlayer}，由它每 tick 执行
 *
 * v1 只观察：指标看 {@link SwarmMetrics}，不做奖励回传/在线学习。
 */
public final class SwarmAgentBody implements BodyAdapter {

    /** 决策间隔：1~2 秒，逐 bot 随机错峰（100 bot 不会同一 tick 一起跑）。 */
    public static final long MIN_DECISION_MS = 1000;
    public static final long MAX_DECISION_MS = 2000;

    private final SwarmPlayer player;
    private MlpPolicy policy;
    private RawInputPolicy rawPolicy;
    private boolean controlModel;

    private final Map<String, Integer> actionCounts = new LinkedHashMap<>();
    private long decisions;
    private long failures;
    private long lastDecisionAt;
    private long nextDecisionAt;
    private String lastLabel = "idle";
    /** 控制模型连续输出 idle 的次数；超过阈值回退启发式，避免 100 bot 集体站桩。 */
    private int idleStreak = 0;
    /** 控制模型连续 idle 后，用启发式接管一小段，避免整群站桩。 */
    private long heuristicUntil = 0;
    private long lastProductiveAt;
    /** 基础资源采集：最近目标 / 下次扫描时间。 */
    private net.minecraft.core.BlockPos resourceTarget;
    private long nextGatherScanAt;
    private long nextCraftAt;
    private boolean resourceStone;

    private Vec3 wanderTarget;
    private long wanderPickedAt;
    private RawInputPolicy.ControlState lastControl = RawInputPolicy.ControlState.idle();
    private float prevYaw;
    private float prevPitch;
    private double prevYawDelta;
    private double prevPitchDelta;

    public SwarmAgentBody(SwarmPlayer player, MlpPolicy policy) {
        this.player = player;
        this.prevYaw = player.getYRot();
        this.prevPitch = player.getXRot();
        this.nextDecisionAt = now() + ThreadLocalRandom.current().nextLong(0, MAX_DECISION_MS);
        this.lastProductiveAt = now();
        setPolicy(policy);
    }

    /** 换策略（null = 纯启发式）；运行中 reloadPolicy 会用。 */
    public synchronized void setPolicy(MlpPolicy newPolicy) {
        this.policy = newPolicy;
        this.rawPolicy = newPolicy != null ? new RawInputPolicy(newPolicy) : null;
        this.controlModel = rawPolicy != null && RawInputPolicy.isControlModel(newPolicy);
    }

    /* -------------------------------- tick -------------------------------- */

    /** 由 {@link SwarmRuntime#onPlayerTick} 每 tick 调用。 */
    public void onTick(long nowMs) {
        if (player.isRemoved() || player.isDeadOrDying()) return;
        if (nowMs < nextDecisionAt) return;
        nextDecisionAt = nowMs + ThreadLocalRandom.current().nextLong(MIN_DECISION_MS, MAX_DECISION_MS + 1);
        decide();
    }

    /* -------------------------------- 决策 -------------------------------- */

    /** 手动触发一次决策（测试/命令用）。 */
    public void decide() {
        long now = now();
        // 饿的时候先打猎；否则资源链优先。
        if (maybeHunt(now)) {
            decisions++;
            lastDecisionAt = now;
            return;
        }
        // 基础资源采集优先于 MLP：先让蜂群真的会找木头，而不是只在出生点扎堆。
        if (maybeGather(now)) {
            decisions++;
            lastDecisionAt = now;
            return;
        }
        Map<String, Double> features;
        try {
            features = buildFeatures(now);
        } catch (Throwable t) {
            failures++;
            Log.warn("[swarm] " + name() + " 读特征失败：" + t);
            applyHeuristic(null);
            return;
        }
        try {
            if (policy == null || !MlpPolicy.isEnabled()) {
                applyHeuristic(features);
            } else if (controlModel) {
                long nowMs = now();
                if (nowMs < heuristicUntil) {
                    idleStreak = 0;
                    applyHeuristicCounted(features);
                } else {
                    RawInputPolicy.ControlState c = sanitizeControl(rawPolicy.decideFromFeatures(features));
                    String label = controlLabel(c);
                    if ("idle".equals(label)) {
                        if (++idleStreak >= 2) {
                            idleStreak = 0;
                            heuristicUntil = nowMs + 8_000L;
                            applyHeuristicCounted(features);
                        } else {
                            applyControl(c, label);
                        }
                    } else {
                        idleStreak = 0;
                        applyControl(c, label);
                    }
                }
            } else {
                double[] out = policy.forward(policy.featureVector(features));
                String label = policy.labelOf(policy.argmax(out));
                applyHighLevel(label == null ? "WANDER" : label);
            }
            decisions++;
            lastDecisionAt = now;
        } catch (Throwable t) {
            failures++;
            Log.warn("[swarm] " + name() + " 决策失败，回退启发式：" + t);
            applyHeuristic(features);
        }
    }

    /** 底层控制 → 指标标签（动作分布/分化统计用）。 */
    private static String controlLabel(RawInputPolicy.ControlState c) {
        if (c.attack()) return "attack";
        if (c.use()) return "use";
        if (c.moving()) return c.sprint() ? "sprint" : "move";
        if (c.jump()) return "jump";
        return "idle";
    }

    /** MLP 合成模型偏 use；空手 use 没有收益，还会让 bot 站着挥手。 */
    private RawInputPolicy.ControlState sanitizeControl(RawInputPolicy.ControlState c) {
        if (c != null && c.use() && player.getMainHandItem().isEmpty()) {
            return new RawInputPolicy.ControlState(c.forward(), c.back(), c.left(), c.right(),
                    c.jump(), c.sprint(), c.sneak(), c.yawDelta(), c.pitchDelta(),
                    c.attack(), false, c.hotbar());
        }
        return c;
    }

    private void applyControl(RawInputPolicy.ControlState c, String label) {
        c = sanitizeControl(c);
        lastControl = c;
        player.setControl(c);
        // 合成模型的 pitch 增量会一路累积到 85°（截图里全群仰头）；
        // 非攻击/使用时把视线拉回水平，攻击目标仍由 lookAtPoint 负责。
        if (!c.attack() && !c.use()) player.setXRot(0f);
        lastLabel = label;
        actionCounts.merge(label, 1, Integer::sum);
        if (c.moving() || c.attack() || c.use()) lastProductiveAt = now();
        // 攻击/使用时看一眼最近目标，避免对着墙挥
        if (c.attack()) {
            Entity target = nearestTarget(null, 4.0);
            if (target != null) {
                player.lookAtPoint(target.getX(), target.getEyeY(), target.getZ());
            }
        }
    }

    /** 写控制并记住"上一决策输入"（特征里的 prev_* 用）。 */
    private void setControlState(RawInputPolicy.ControlState c) {
        lastControl = c;
        player.setControl(c);
        if (!c.attack() && !c.use()) player.setXRot(0f);
    }

    /** 高层动作（旧模型 WANDER/FLEE/... 的输出）→ 底层控制。 */
    private void applyHighLevel(String rawLabel) {
        String label = rawLabel == null ? "WANDER" : rawLabel.trim().toUpperCase(Locale.ROOT);
        actionCounts.merge(label, 1, Integer::sum);
        lastLabel = label;
        switch (label) {
            case "FLEE" -> flee();
            case "ATTACK" -> chase("ATTACK");
            case "HUNT" -> chase("HUNT");
            case "EAT" -> {
                if (tryEat()) {
                    lastProductiveAt = now();
                } else {
                    wander(false);
                }
            }
            case "GOTO" -> wander(true);
            case "IDLE", "STAY", "WAIT", "SLEEP" -> hold();
            case "WANDER" -> wander(false);
            default -> wander(false);
        }
    }

    /** 没有模型时的保底行为：保命 → 打怪 → 找吃的 → 闲逛。 */
    private void applyHeuristicCounted(Map<String, Double> features) {
        applyHeuristic(features);
        actionCounts.merge(lastLabel == null ? "idle" : lastLabel, 1, Integer::sum);
    }

    /** 没有模型时的保底行为：保命 → 打怪 → 找吃的 → 闲逛。 */
    private void applyHeuristic(Map<String, Double> features) {
        if (player.getHealth() < 6 && hasFood()) {
            if (tryEat()) {
                lastLabel = "eat";
                actionCounts.merge("EAT", 1, Integer::sum);
                return;
            }
        }
        Entity threat = nearestTarget(Monster.class, 8.0);
        if (threat != null && player.getHealth() < 14) {
            fleeFrom(threat);
            lastLabel = "flee";
            actionCounts.merge("FLEE", 1, Integer::sum);
            return;
        }
        if (threat != null) {
            attackTarget(threat);
            lastLabel = "attack";
            actionCounts.merge("ATTACK", 1, Integer::sum);
            return;
        }
        if (player.getFoodData().getFoodLevel() < 14 && hasFood() && tryEat()) {
            lastLabel = "eat";
            actionCounts.merge("EAT", 1, Integer::sum);
            return;
        }
        wander(false);
    }

    /* ------------------------------ 食物 ------------------------------ */

    /** 饱食度低且背包没食物 → 就近打动物（先让 bot 能自己续命）。 */
    private boolean maybeHunt(long now) {
        if (player.getFoodData().getFoodLevel() >= 14 || hasFood()) return false;
        if (player.getHealth() < 8) return false;
        Entity animal = nearestTarget(net.minecraft.world.entity.animal.Animal.class, 24.0);
        if (animal == null) return false;
        attackTarget(animal);
        lastLabel = "hunt";
        actionCounts.merge("hunt", 1, Integer::sum);
        lastProductiveAt = now;
        return true;
    }

    /* ------------------------------ 基础资源采集 ------------------------------ */

    /**
     * 简单资源采集：扫附近原木 → 走过去 → 空手挖。
     * 不做 A*（100 bot 同时寻路会压 tick），靠直走 + 卡住自救；先让“会找资源”成立。
     */
    private boolean maybeGather(long now) {
        if (player.isUsingItem() || player.getHealth() < 12) return false;
        if (nearestTarget(Monster.class, 8.0) != null) return false;

        int logs = com.dshmc.server.ServerInteract.countItemEnding(player, "_log");
        int planks = com.dshmc.server.ServerInteract.countItemEnding(player, "_planks");
        int pick = com.dshmc.server.ServerInteract.countItemEnding(player, "_pickaxe");
        int cobble = com.dshmc.server.ServerInteract.countItemBare(player, "cobblestone");

        // 工具链：原木 → 木镐 → 石头 → 石镐/石剑。做得成比"继续漫无目的"优先。
        if (now >= nextCraftAt) {
            nextCraftAt = now + 2500;
            if (pick == 0 && (logs >= 2 || planks >= 5)) {
                int made = com.dshmc.bridge.ServerCraft.craftWithDeps(
                        player.getServer(), player, "wooden_pickaxe", 1);
                if (made > 0) {
                    player.equipItemEnding("_pickaxe");
                    mark("craft", now);
                    return true;
                }
            } else if (pick > 0 && cobble >= 3) {
                int made = com.dshmc.bridge.ServerCraft.craftWithDeps(
                        player.getServer(), player, "stone_pickaxe", 1);
                if (made > 0) {
                    player.equipItemEnding("_pickaxe");
                    mark("craft", now);
                    return true;
                }
                made = com.dshmc.bridge.ServerCraft.craftWithDeps(
                        player.getServer(), player, "stone_sword", 1);
                if (made > 0) {
                    player.equipItemEnding("_sword");
                    mark("craft", now);
                    return true;
                }
            }
        }

        boolean wantStone = pick > 0 && cobble < 3;
        if (resourceTarget != null) {
            var st = player.level().getBlockState(resourceTarget);
            boolean valid = resourceStone
                    ? st.is(net.minecraft.world.level.block.Blocks.STONE)
                        || st.is(net.minecraft.world.level.block.Blocks.DEEPSLATE)
                    : st.is(net.minecraft.tags.BlockTags.LOGS);
            if (!valid) resourceTarget = null;
        }
        if (resourceTarget == null) {
            if (now < nextGatherScanAt) return false;
            nextGatherScanAt = now + 3500;
            resourceStone = wantStone;
            resourceTarget = wantStone ? findNearbyStone(10) : findNearbyLog(12);
            // 没有石头就先找木头；没有木头就交给 MLP/闲逛。
            if (resourceTarget == null && wantStone) {
                resourceStone = false;
                resourceTarget = findNearbyLog(12);
            }
        }
        if (resourceTarget == null) return false;
        if (resourceStone) {
            player.equipItemEnding("_pickaxe");
        }
        double dx = resourceTarget.getX() + 0.5 - player.getX();
        double dy = resourceTarget.getY() + 0.5 - player.getY();
        double dz = resourceTarget.getZ() + 0.5 - player.getZ();
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (Math.abs(dy) > 2.5) {
            resourceTarget = null;
            return false;
        }
        if (dist <= 3.6) {
            if (com.dshmc.server.ServerActions.dig(player, resourceTarget)) {
                mark(resourceStone ? "mine" : "gather", now);
                resourceTarget = null;
                nextGatherScanAt = now + 2000;
                return true;
            }
            resourceTarget = null;
            return false;
        }
        player.faceToward(resourceTarget.getX() + 0.5, resourceTarget.getZ() + 0.5);
        setControlState(new RawInputPolicy.ControlState(
                true, false, false, false, false, false, false,
                0f, 0f, false, false, -1));
        mark(resourceStone ? "mine" : "gather", now);
        return true;
    }

    private void mark(String label, long now) {
        lastLabel = label;
        actionCounts.merge(label, 1, Integer::sum);
        lastProductiveAt = now;
    }

    /** 在半径内按 2 格步长找最近的石头/深板岩。 */
    private net.minecraft.core.BlockPos findNearbyStone(int radius) {
        var level = player.level();
        net.minecraft.core.BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        int px = player.getBlockX(), py = player.getBlockY(), pz = player.getBlockZ();
        for (int x = px - radius; x <= px + radius; x += 2) {
            for (int z = pz - radius; z <= pz + radius; z += 2) {
                for (int y = py - 3; y <= py + 1; y++) {
                    net.minecraft.core.BlockPos p = new net.minecraft.core.BlockPos(x, y, z);
                    var st = level.getBlockState(p);
                    if (!st.is(net.minecraft.world.level.block.Blocks.STONE)
                            && !st.is(net.minecraft.world.level.block.Blocks.DEEPSLATE)) continue;
                    // 只挖地表下 5 格以内的石头，避免 100 bot 一路挖进深洞/洞穴。
                    int surface = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
                    if (y < surface - 5) continue;
                    double d = p.distSqr(player.blockPosition());
                    if (d < bestD) {
                        bestD = d;
                        best = p;
                    }
                }
            }
        }
        return best;
    }

    /** 在半径内按 2 格步长找最近的、高度差 ≤2 的原木。 */
    private net.minecraft.core.BlockPos findNearbyLog(int radius) {
        var level = player.level();
        net.minecraft.core.BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        int px = player.getBlockX(), py = player.getBlockY(), pz = player.getBlockZ();
        for (int x = px - radius; x <= px + radius; x += 2) {
            for (int z = pz - radius; z <= pz + radius; z += 2) {
                for (int y = py - 2; y <= py + 2; y++) {
                    net.minecraft.core.BlockPos p = new net.minecraft.core.BlockPos(x, y, z);
                    if (!level.getBlockState(p).is(net.minecraft.tags.BlockTags.LOGS)) continue;
                    double d = p.distSqr(player.blockPosition());
                    if (d < bestD) {
                        bestD = d;
                        best = p;
                    }
                }
            }
        }
        return best;
    }

    /* ------------------------------ 具体行为 ------------------------------ */

    private void wander(boolean sprint) {
        long now = now();
        if (wanderTarget == null
                || player.position().distanceTo(wanderTarget) < 2.0
                || now - wanderPickedAt > 12_000) {
            double angle = ThreadLocalRandom.current().nextDouble() * Math.PI * 2;
            double dist = 6 + ThreadLocalRandom.current().nextDouble() * 14;
            wanderTarget = new Vec3(player.getX() + Math.cos(angle) * dist,
                    player.getY(), player.getZ() + Math.sin(angle) * dist);
            wanderPickedAt = now;
        }
        player.faceToward(wanderTarget.x, wanderTarget.z);
        setControlState(new RawInputPolicy.ControlState(
                true, false, false, false, false, sprint, false,
                0f, 0f, false, false, -1));
        lastLabel = sprint ? "goto" : "wander";
        if (sprint) lastProductiveAt = now;
    }

    private void hold() {
        setControlState(RawInputPolicy.ControlState.idle());
        lastLabel = "idle";
    }

    private void flee() {
        Entity threat = nearestTarget(Monster.class, 24.0);
        if (threat == null) {
            wander(true);
            return;
        }
        fleeFrom(threat);
        lastLabel = "flee";
        lastProductiveAt = now();
    }

    private void fleeFrom(Entity threat) {
        double dx = player.getX() - threat.getX();
        double dz = player.getZ() - threat.getZ();
        double len = Math.hypot(dx, dz);
        if (len < 1e-3) {
            dx = 1;
            dz = 0;
            len = 1;
        }
        double tx = player.getX() + dx / len * 10;
        double tz = player.getZ() + dz / len * 10;
        player.faceToward(tx, tz);
        setControlState(new RawInputPolicy.ControlState(
                true, false, false, false, false, true, false,
                0f, 0f, false, false, -1));
    }

    private void chase(String mode) {
        Entity target = "HUNT".equals(mode) ? nearestTarget(Animal.class, 32.0) : nearestTarget(Monster.class, 24.0);
        if (target == null) {
            target = nearestTarget(null, 24.0);
        }
        if (target == null) {
            wander(true);
            return;
        }
        attackTarget(target);
        lastLabel = "HUNT".equals(mode) ? "hunt" : "attack";
        lastProductiveAt = now();
    }

    private void attackTarget(Entity target) {
        // 优先换武器：挖矿后主手可能是镐，不能拿镐当剑用。
        if (!player.equipItemEnding("_sword")) {
            if (!player.equipItemEnding("_axe")) player.equipItemEnding("_pickaxe");
        }
        double dist = target.distanceTo(player);
        player.lookAtPoint(target.getX(), target.getEyeY(), target.getZ());
        if (dist <= 3.0) {
            setControlState(new RawInputPolicy.ControlState(
                    false, false, false, false, false, false, false,
                    0f, 0f, true, false, -1));
        } else {
            player.faceToward(target.getX(), target.getZ());
            setControlState(new RawInputPolicy.ControlState(
                    true, false, false, false, false, true, false,
                    0f, 0f, false, false, -1));
        }
    }

    /** 找目标：type 为 null 表示任意非玩家生物。 */
    private Entity nearestTarget(Class<? extends Entity> type, double radius) {
        if (!(player.level() instanceof ServerLevel lv)) return null;
        List<Entity> list = lv.getEntities(player, player.getBoundingBox().inflate(radius),
                e -> e.isAlive() && e != player && e instanceof LivingEntity
                        && !(e instanceof Player)
                        && (type == null || type.isInstance(e)));
        Entity best = null;
        double bestD = Double.MAX_VALUE;
        for (Entity e : list) {
            double d = e.distanceToSqr(player);
            if (d < bestD) {
                bestD = d;
                best = e;
            }
        }
        return best;
    }

    /* -------------------------------- 吃饭 -------------------------------- */

    private boolean hasFood() {
        var inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.getFoodProperties(null) != null) return true;
        }
        return false;
    }

    /** 开始吃东西（和 BrainRunner.eatSomething 同口径：先熟后生，正在吃就不重开）。 */
    private boolean tryEat() {
        if (player.isUsingItem()) {
            setControlState(RawInputPolicy.ControlState.idle());
            return true;
        }
        var inv = player.getInventory();
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack st = inv.getItem(i);
                if (st.isEmpty() || st.getFoodProperties(null) == null) continue;
                String foodId = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
                boolean cooked = foodId.startsWith("cooked_") || foodId.equals("baked_potato")
                        || foodId.equals("bread") || foodId.equals("golden_apple");
                if (pass == 0 && !cooked) continue;
                if (pass == 1 && cooked) continue;
                if (i < 9) {
                    inv.selected = i;
                } else {
                    ItemStack prev = inv.getItem(inv.selected);
                    inv.setItem(inv.selected, st);
                    inv.setItem(i, prev);
                }
                try {
                    player.gameMode.useItem(player, (ServerLevel) player.level(),
                            player.getMainHandItem(), InteractionHand.MAIN_HAND);
                } catch (Throwable t) {
                    Log.warn("[swarm] " + name() + " 进食失败：" + t);
                    return false;
                }
                setControlState(RawInputPolicy.ControlState.idle());
                return true;
            }
        }
        return false;
    }

    /* ------------------------------ 特征构造 ------------------------------ */

    /**
     * 服务端能看到的特征：Snapshot 的 26 维（旧 C# 模型）+ 原始输入近似量。
     *
     * 真正的客户端原始输入（鼠标增量/上一帧按键）在服务端拿不到；这里用
     * "上一决策到现在的朝向变化/速度/控制状态"近似，模型缺的特征按 0 补
     * （见 {@link MlpPolicy#featureVector}）。所以上线模型建议用服务端特征训练，
     * 或者接受 v1 的近似精度。
     */
    private Map<String, Double> buildFeatures(long now) {
        Map<String, Double> f = new LinkedHashMap<>();
        double idleSecs = (now - lastProductiveAt) / 1000.0;

        // 旧 C# 6 类模型用的 26 维（Snapshot/Feature）
        Feature feat = Snapshot.read(player, idleSecs, Map.of());
        for (Map.Entry<String, Object> e : feat.toMap().entrySet()) {
            if (e.getValue() instanceof Number n) {
                f.put(e.getKey(), n.doubleValue());
            }
        }

        ServerLevel level = (ServerLevel) player.level();
        BlockPos feet = player.blockPosition();
        double yaw = player.getYRot();
        double pitch = player.getXRot();
        double yawDelta = wrapDegrees(yaw - prevYaw);
        double pitchDelta = pitch - prevPitch;
        Vec3 motion = player.getDeltaMovement();
        long dayTime = level.getDayTime();
        float yawRad = (float) Math.toRadians(yaw);

        // ---- 通用别名（不同模型可能用 camelCase / snake_case） ----
        putAll(f,
                "x", player.getX(), "z", player.getZ(),
                "posX", player.getX(), "posY", player.getY(), "posZ", player.getZ(),
                "yaw", yaw, "pitch", pitch,
                "yawDelta", yawDelta, "pitchDelta", pitchDelta,
                "yaw_delta", yawDelta, "pitch_delta", pitchDelta,
                "velX", motion.x, "velY", motion.y, "velZ", motion.z,
                "onGround", player.onGround() ? 1.0 : 0.0,
                "on_ground", player.onGround() ? 1.0 : 0.0,
                "inWater", player.isInWater() ? 1.0 : 0.0,
                "in_water", player.isInWater() ? 1.0 : 0.0,
                "sprinting", player.isSprinting() ? 1.0 : 0.0,
                "sneaking", player.isShiftKeyDown() ? 1.0 : 0.0,
                "onFire", player.isOnFire() ? 1.0 : 0.0,
                "light", (double) level.getMaxLocalRawBrightness(feet),
                "dayTime", (double) dayTime, "day_time", (double) dayTime,
                "isNight", ServerObservation.isNight(dayTime) ? 1.0 : 0.0,
                "is_night", ServerObservation.isNight(dayTime) ? 1.0 : 0.0,
                "attackCooldown", player.getAttackStrengthScale(0.5f),
                "selectedSlot", (double) player.getInventory().selected,
                "timeSinceDecisionMs", lastDecisionAt == 0 ? 0.0 : (double) (now - lastDecisionAt),
                "idleSecs", idleSecs,
                "ticks", (double) player.ticks(),
                "deaths", (double) player.deaths());

        addRawInputFeatures(f, level, feet, yawRad, yaw, pitch, motion, dayTime);

        // 上一决策的控制状态（近似"上一帧输入"）
        f.put("prev_forward", lastControl.forward() ? 1.0 : 0.0);
        f.put("prev_back", lastControl.back() ? 1.0 : 0.0);
        f.put("prev_left", lastControl.left() ? 1.0 : 0.0);
        f.put("prev_right", lastControl.right() ? 1.0 : 0.0);
        f.put("prev_jump", lastControl.jump() ? 1.0 : 0.0);
        f.put("prev_sprint", lastControl.sprint() ? 1.0 : 0.0);
        f.put("prev_sneak", lastControl.sneak() ? 1.0 : 0.0);
        f.put("prev_attack", lastControl.attack() ? 1.0 : 0.0);
        f.put("prev_use", lastControl.use() ? 1.0 : 0.0);
        f.put("prev_hotbar", (double) lastControl.hotbar());
        f.put("prev_yaw_delta", prevYawDelta);
        f.put("prev_pitch_delta", prevPitchDelta);
        // 记录"观察时"的朝向（不是决策后转过的朝向），下一次 yawDelta 才是真实变化
        prevYaw = (float) yaw;
        prevPitch = (float) pitch;
        prevYawDelta = yawDelta;
        prevPitchDelta = pitchDelta;
        return f;
    }

    /** 一次写入多对 key/value（值统一转 Double）。 */
    private static void putAll(Map<String, Double> f, Object... kv) {
        for (int i = 0; i + 1 < kv.length; i += 2) {
            f.put((String) kv[i], ((Number) kv[i + 1]).doubleValue());
        }
    }

    /* ---------- T2（tools/mlp-gpu）raw-input 模型的 82 维特征 ---------- */

    private static final List<String> BLOCK_CATS =
            List.of("log", "planks", "stone", "ore", "water", "lava", "station", "torch");
    private static final List<String> ENTITY_CATS =
            List.of("hostile", "player", "animal", "item");
    private static final int BLOCK_SCAN_RADIUS = 6;
    private static final double ENTITY_SCAN_RADIUS = 16.0;

    /**
     * 服务端近似客户端 InputRecorder 的 obs.* 特征。
     *
     * 真客户端记录（鼠标增量、方块/实体节流缓存）在服务端拿不到，这里用
     * 服务端活世界现算：朝向/速度/hp/food/背包/附近方块与实体/光照/昼夜。
     * 缺的特征由 {@link MlpPolicy#featureVector} 按 0 补。
     */
    private void addRawInputFeatures(Map<String, Double> f, ServerLevel level, BlockPos feet,
                                     float yawRad, double yaw, double pitch, Vec3 motion,
                                     long dayTime) {
        var inv = player.getInventory();
        int total = 0;
        int empty = 0;
        int food = 0;
        int logs = 0;
        int stone = 0;
        int torch = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) {
                empty++;
                continue;
            }
            total += st.getCount();
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
            if (st.getFoodProperties(null) != null) food += st.getCount();
            if (id.endsWith("_log") || id.endsWith("_wood")) logs += st.getCount();
            if (id.contains("stone") || id.contains("cobble") || id.equals("deepslate")) stone += st.getCount();
            if (id.equals("torch")) torch += st.getCount();
        }

        f.put("prev.forward", lastControl.forward() ? 1.0 : 0.0);
        f.put("prev.back", lastControl.back() ? 1.0 : 0.0);
        f.put("prev.left", lastControl.left() ? 1.0 : 0.0);
        f.put("prev.right", lastControl.right() ? 1.0 : 0.0);
        f.put("prev.jump", lastControl.jump() ? 1.0 : 0.0);
        f.put("prev.sprint", lastControl.sprint() ? 1.0 : 0.0);
        f.put("prev.sneak", lastControl.sneak() ? 1.0 : 0.0);
        f.put("prev.attack", lastControl.attack() ? 1.0 : 0.0);
        f.put("prev.use", lastControl.use() ? 1.0 : 0.0);
        f.put("prev.hotbar", (double) inv.selected);
        f.put("prev.hotbarKey", -1.0);
        f.put("prev.yawDelta", prevYawDelta);
        f.put("prev.pitchDelta", prevPitchDelta);
        f.put("prev.impulseForward", (lastControl.forward() ? 1.0 : 0.0) - (lastControl.back() ? 1.0 : 0.0));
        f.put("prev.impulseLeft", (lastControl.left() ? 1.0 : 0.0) - (lastControl.right() ? 1.0 : 0.0));

        f.put("obs.rotYaw", yaw);
        f.put("obs.rotYawSin", Math.sin(yawRad));
        f.put("obs.rotYawCos", Math.cos(yawRad));
        f.put("obs.rotPitch", pitch);
        f.put("obs.velX", motion.x);
        f.put("obs.velY", motion.y);
        f.put("obs.velZ", motion.z);
        f.put("obs.onGround", player.onGround() ? 1.0 : 0.0);
        f.put("obs.inWater", player.isInWater() ? 1.0 : 0.0);
        f.put("obs.onFire", player.isOnFire() ? 1.0 : 0.0);
        f.put("obs.hp", (double) player.getHealth());
        f.put("obs.maxHp", (double) player.getMaxHealth());
        f.put("obs.food", (double) player.getFoodData().getFoodLevel());
        f.put("obs.saturation", (double) player.getFoodData().getSaturationLevel());
        f.put("obs.air", (double) player.getAirSupply());
        f.put("obs.maxAir", (double) player.getMaxAirSupply());
        f.put("obs.inv.total", (double) total);
        f.put("obs.inv.empty", (double) empty);
        f.put("obs.inv.food", (double) food);
        f.put("obs.inv.logs", (double) logs);
        f.put("obs.inv.stone", (double) stone);
        f.put("obs.inv.torch", (double) torch);

        // 方块类附近特征（8 个类别，半径 6 一次扫描，取最近）
        Map<String, double[]> blocks = scanBlocks(level, feet);
        for (String cat : BLOCK_CATS) {
            double[] v = blocks.get(cat);
            f.put("obs.blocks." + cat + ".d", v == null ? 999.0 : v[0]);
            f.put("obs.blocks." + cat + ".yawSin", v == null ? 0.0 : v[1]);
            f.put("obs.blocks." + cat + ".yawCos", v == null ? 0.0 : v[2]);
        }

        // 实体类特征（hostile/player/animal/item）
        Map<String, double[]> ents = scanEntities();
        for (String cat : ENTITY_CATS) {
            double[] v = ents.get(cat);
            f.put("obs.entities." + cat + ".d", v == null ? 999.0 : v[0]);
            f.put("obs.entities." + cat + ".yawSin", v == null ? 0.0 : v[1]);
            f.put("obs.entities." + cat + ".yawCos", v == null ? 0.0 : v[2]);
            f.put("obs.entities." + cat + ".count", v == null ? 0.0 : v[3]);
        }

        double dayFrac = Math.floorMod(dayTime, 24000L) / 24000.0 * Math.PI * 2;
        f.put("obs.dayTimeSin", Math.sin(dayFrac));
        f.put("obs.dayTimeCos", Math.cos(dayFrac));
        f.put("obs.raining", level.isRaining() ? 1.0 : 0.0);
        f.put("obs.light.block", (double) level.getBrightness(LightLayer.BLOCK, feet));
        f.put("obs.light.sky", (double) level.getBrightness(LightLayer.SKY, feet));
    }

    /** 扫描附近方块，按类别取最近的一个：{d, 相对朝向 sin, cos}。 */
    private Map<String, double[]> scanBlocks(ServerLevel level, BlockPos feet) {
        Map<String, double[]> out = new HashMap<>();
        int r = BLOCK_SCAN_RADIUS;
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    BlockPos pos = feet.offset(dx, dy, dz);
                    BlockState st = level.getBlockState(pos);
                    if (st.isAir()) continue;
                    String cat = blockCategory(BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath());
                    if (cat == null) continue;
                    double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                    double[] cur = out.get(cat);
                    if (cur == null || dist < cur[0]) {
                        double rel = Math.toRadians(relativeYaw(Math.toDegrees(Math.atan2(-dx, dz))));
                        out.put(cat, new double[]{dist, Math.sin(rel), Math.cos(rel)});
                    }
                }
            }
        }
        return out;
    }

    /** 扫描附近实体，按类别：{最近距离, sin, cos, 数量}。 */
    private Map<String, double[]> scanEntities() {
        Map<String, double[]> out = new HashMap<>();
        ServerLevel level = (ServerLevel) player.level();
        List<Entity> list = level.getEntities(player,
                player.getBoundingBox().inflate(ENTITY_SCAN_RADIUS),
                e -> e != player && e.isAlive());
        for (Entity e : list) {
            String cat;
            if (e instanceof Monster) cat = "hostile";
            else if (e instanceof Player) cat = "player";
            else if (e instanceof Animal) cat = "animal";
            else if (e instanceof ItemEntity) cat = "item";
            else continue;
            double dx = e.getX() - player.getX();
            double dz = e.getZ() - player.getZ();
            double dist = Math.sqrt(e.distanceToSqr(player));
            double[] cur = out.get(cat);
            double rel = Math.toRadians(relativeYaw(Math.toDegrees(Math.atan2(-dx, dz))));
            if (cur == null) {
                out.put(cat, new double[]{dist, Math.sin(rel), Math.cos(rel), 1});
            } else {
                cur[3] += 1;
                if (dist < cur[0]) {
                    cur[0] = dist;
                    cur[1] = Math.sin(rel);
                    cur[2] = Math.cos(rel);
                }
            }
        }
        return out;
    }

    /** 目标世界朝向相对玩家朝向的夹角（度，-180..180）。 */
    private double relativeYaw(double worldYaw) {
        return wrapDegrees(worldYaw - player.getYRot());
    }

    /** 方块 id → 观察类别（InputRecorder 的 blocks.* 口径）。 */
    private static String blockCategory(String id) {
        if (id.endsWith("_log") || id.endsWith("_wood")) return "log";
        if (id.endsWith("_planks")) return "planks";
        if (id.endsWith("_ore") || id.equals("ancient_debris")) return "ore";
        if (id.equals("water")) return "water";
        if (id.equals("lava")) return "lava";
        if (id.equals("torch") || id.equals("wall_torch")) return "torch";
        if (id.contains("crafting_table") || id.contains("furnace") || id.contains("chest")
                || id.contains("anvil")) return "station";
        if (id.contains("stone") || id.contains("cobble") || id.equals("deepslate")
                || id.equals("andesite") || id.equals("diorite") || id.equals("granite")
                || id.equals("tuff")) return "stone";
        return null;
    }
    private static double wrapDegrees(double deg) {
        double d = deg % 360.0;
        if (d >= 180) d -= 360;
        if (d < -180) d += 360;
        return d;
    }

    /* ------------------------------ BodyAdapter ------------------------------ */

    @Override
    public String bodyName() {
        return "swarm:" + name();
    }

    @Override
    public List<String> capabilities() {
        return BodyContract.SWARM_CAPABILITIES;
    }

    @Override
    public BodyContract.Observation observe() {
        if (player.isRemoved() || player.isDeadOrDying()) return null;
        return ServerObservation.read(player, bodyName(), capabilities());
    }

    @Override
    public BodyContract.ActionResult act(BodyContract.Action action) {
        if (action == null) return BodyContract.ActionResult.failure(null, "action 为 null");
        String req = action.requestId();
        List<String> errors = action.validate();
        if (!errors.isEmpty()) {
            return BodyContract.ActionResult.failure(req, String.join("；", errors));
        }
        if (player.isRemoved()) return BodyContract.ActionResult.failure(req, "removed");
        String act = BodyContract.normalizeAction(action.action());
        try {
            return switch (act) {
                case "stop" -> {
                    player.clearControl();
                    yield BodyContract.ActionResult.success(req, "stopped");
                }
                case "wait" -> {
                    setControlState(RawInputPolicy.ControlState.idle());
                    yield BodyContract.ActionResult.success(req, "waiting");
                }
                case "look_at" -> {
                    if (action.has("x") || action.has("y") || action.has("z")) {
                        player.lookAtPoint(action.num("x", player.getX()),
                                action.num("y", player.getEyeY()), action.num("z", player.getZ()));
                        yield BodyContract.ActionResult.success(req, "looking");
                    }
                    Entity target = findEntity(action.str("name", action.str("entity", null)), 24);
                    if (target == null) yield BodyContract.ActionResult.failure(req, "entity-not-found");
                    player.lookAtPoint(target.getX(), target.getEyeY(), target.getZ());
                    yield BodyContract.ActionResult.success(req, "looking");
                }
                case "move_to" -> {
                    // 蜂群没有 A*：只朝目标方向走一个决策周期，上层要自己重发
                    double tx = action.num("x", player.getX());
                    double tz = action.num("z", player.getZ());
                    player.faceToward(tx, tz);
                    setControlState(new RawInputPolicy.ControlState(
                            true, false, false, false, false, false, false,
                            0f, 0f, false, false, -1));
                    yield BodyContract.ActionResult.success(req, "moving");
                }
                case "attack_entity" -> {
                    Entity target = findEntity(action.str("name", action.str("entity", null)), 24);
                    if (target == null) yield BodyContract.ActionResult.failure(req, "entity-not-found");
                    attackTarget(target);
                    yield BodyContract.ActionResult.success(req, "attacking");
                }
                case "eat" -> tryEat()
                        ? BodyContract.ActionResult.success(req, "eating")
                        : BodyContract.ActionResult.failure(req, "no-food");
                case "say" -> say(req, action.str("text", null));
                case "use" -> {
                    setControlState(new RawInputPolicy.ControlState(
                            false, false, false, false, false, false, false,
                            0f, 0f, false, true, -1));
                    yield BodyContract.ActionResult.success(req, "using");
                }
                default -> BodyContract.ActionResult.failure(req, "unsupported: " + act);
            };
        } catch (Throwable t) {
            return BodyContract.ActionResult.failure(req, t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private BodyContract.ActionResult say(String req, String text) {
        if (text == null || text.isBlank()) return BodyContract.ActionResult.failure(req, "text-empty");
        try {
            player.getServer().getPlayerList().broadcastSystemMessage(
                    Component.literal("<" + name() + "> " + text), false);
            return BodyContract.ActionResult.success(req, "said", Map.of("text", text));
        } catch (Throwable t) {
            return BodyContract.ActionResult.failure(req, "say-failed");
        }
    }

    private Entity findEntity(String name, double radius) {
        if (name == null || name.isBlank()) return null;
        if (!(player.level() instanceof ServerLevel lv)) return null;
        String needle = name.trim().toLowerCase(Locale.ROOT);
        List<Entity> list = lv.getEntities(player, player.getBoundingBox().inflate(radius),
                e -> e.isAlive() && e != player);
        for (Entity e : list) {
            String custom = e.getName().getString().toLowerCase(Locale.ROOT);
            String type = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath();
            if (custom.equals(needle) || type.equals(needle)) return e;
        }
        return null;
    }

    /* -------------------------------- 采样/状态 -------------------------------- */

    /** 指标采样（SwarmRuntime 每 5 秒调用一次）。 */
    /** 背包资源分类计数（M7 全局正反馈的可观测入口）。 */
    public Map<String, Integer> resourceCounts() {
        LinkedHashMap<String, Integer> out = new LinkedHashMap<>();
        var inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
            String cat = null;
            if (id.endsWith("_log") || id.endsWith("_wood")) cat = "logs";
            else if (id.endsWith("_planks")) cat = "planks";
            else if (id.equals("cobblestone")) cat = "cobble";
            else if (id.endsWith("_pickaxe") || id.endsWith("_sword") || id.endsWith("_axe")) cat = "tools";
            else if (id.equals("torch")) cat = "torches";
            else if (st.getFoodProperties(null) != null) cat = "food";
            if (cat != null) out.merge(cat, st.getCount(), Integer::sum);
        }
        return out;
    }

    public SwarmMetrics.BotSample sample() {
        int items = 0;
        var inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty()) items += st.getCount();
        }
        return new SwarmMetrics.BotSample(
                name(),
                !player.isDeadOrDying(),
                player.getHealth(),
                player.getFoodData().getFoodLevel(),
                player.getX(), player.getY(), player.getZ(),
                player.deaths(),
                items,
                new LinkedHashMap<>(actionCounts),
                lastLabel);
    }

    /** status()/命令输出用的单 bot 摘要。 */
    public Map<String, Object> statusMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name());
        m.put("alive", !player.isDeadOrDying());
        m.put("hp", player.getHealth());
        m.put("food", player.getFoodData().getFoodLevel());
        m.put("pos", List.of(round(player.getX()), round(player.getY()), round(player.getZ())));
        m.put("label", lastLabel);
        m.put("decisions", decisions);
        m.put("failures", failures);
        m.put("deaths", player.deaths());
        m.put("policy", policy == null ? "heuristic" : (controlModel ? "mlp-control" : "mlp-highlevel"));
        return m;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /* -------------------------------- 访问器 -------------------------------- */

    public SwarmPlayer player() {
        return player;
    }

    public MlpPolicy policy() {
        return policy;
    }

    public boolean isControlModel() {
        return controlModel;
    }

    public String lastLabel() {
        return lastLabel;
    }

    public long decisions() {
        return decisions;
    }

    public long failures() {
        return failures;
    }

    public String name() {
        return player.getGameProfile().getName();
    }

    /** Bot 卡住/死亡时由 runtime 重置（清输入、换目标）。 */
    public void resetControl() {
        player.clearControl();
        wanderTarget = null;
    }

    private static long now() {
        return System.currentTimeMillis();
    }
}
