package com.dshmc.brain;

import com.dshmc.bridge.AStar;
import com.dshmc.bridge.DshMcMod;
import com.dshmc.bridge.Log;
import com.dshmc.bridge.Trace;
import com.dshmc.server.FakePlayer;
import com.dshmc.server.ServerActions;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 决策机宿主：挂在服务端 tick 上，定期跑一次 Decide 并执行动作。
 *
 * 这是"她不需要 DSH 也能玩"的最后一块 —— 决策全在游戏进程里，
 * 不经过 HTTP、不依赖任何外部进程。
 *
 * 🔴 三条硬规矩：
 *   1. **异常必须吞掉**：决策机崩了不能让服务端崩。
 *   2. **失败要退避**：连续失败的目标暂时屏蔽，否则会反复撞同一面墙。
 *   3. **人工优先**：玩家发 `/dshmc` 指令时让路（manualUntil）。
 */
@EventBusSubscriber(modid = DshMcMod.MODID)
public final class BrainRunner {

    /** 正在退避的目标（连续失败后临时屏蔽） */
    private static final Map<String, Integer> FAILED = new LinkedHashMap<>();
    private static final Set<String> BLOCKED = ConcurrentHashMap.newKeySet();
    /** 退避到期的绝对时间（按目标；到期自动解除，不再"整 30 秒清一次"） */
    private static final Map<String, Long> BLOCKED_UNTIL = new ConcurrentHashMap<>();
    private static final Random RNG = new Random();

    private static long nextTickAt = 0;
    private static long lastProductiveAt = System.currentTimeMillis();
    /** 上次自动重生的时间（节流） */
    private static long lastRespawnAt = 0;
    /** 重生后的短暂无敌窗口：防止"复活即被怪围死"的死亡循环 */
    private static long respawnInvulnUntil = 0;
    /** 连续死亡检测：上次死亡时间 / 120s 内的连续次数（第二次死亡就换安全点） */
    private static long lastDeathAt = 0;
    private static int deathStreak = 0;
    private static String lastDeathCause = "unknown";
    /** 人工指令之后让路到什么时候 */
    private static volatile long manualUntil = 0;
    private static String currentGoal = null;
    /** 当前目标是什么时候选定的（A3 目标承诺） */
    private static long goalSince = 0;
    private static Decide.Decision lastDecision = null;
    private static int actionFailStreak = 0;
    /** 语料心跳（beat）上一次写的时间 */
    private static long lastBeatAt = 0;
    /** 背包存箱检查的节流 */
    private static long nextStoreCheck = 0;
    /** 睡觉检查的节流 */
    private static long nextSleepCheck = 0;
    /** 夜间最小掩体检查的节流（防幻翼） */
    private static long nextNightShelterCheck = 0;
    /** 掩体动作失败后的重试时间（否则夜里每 500ms 撞一次"没材料"） */
    private static long nightShelterRetryAt = 0;
    /** 这一觉是什么时候开始睡的（原版没跳夜时用来兜底） */
    private static long sleepSince = 0;
    /** 陪伴：注意到玩家的检查节流 */
    private static long nextSocialCheck = 0;
    /** 刚挖到、想拿给玩家看的东西（bare id），showUntil 后恢复原手 */
    private static String showItem = null;
    private static long showUntil = 0;
    private static int showPrevSlot = -1;
    /** 散步：上一段方向（NaN=还没选过） / 休息到什么时候 / 当前这一段的目标 */
    private static double wanderHeading = Double.NaN;
    private static long wanderRestUntil = 0;
    private static BlockPos wanderLegTarget = null;
    /** 这一段散步开始时她在哪 / 连续几次「走了但没动」 */
    private static BlockPos wanderLegStart = null;
    private static int wanderStuck = 0;
    /** 连续几次「附近根本选不出可达目标」（2026-12-02：这种卡死原来不会触发自救） */
    private static int wanderNoTarget = 0;
    /** 玩家移动/静止判定 */
    private static java.util.UUID lastOtherId = null;
    private static double lastOtherX = 0, lastOtherZ = 0;
    private static long playerStillSince = 0;
    /** F1：熔炼失败后的屏蔽时间（避免每 500ms 空跑一次 "没燃料/没原料"） */
    private static long smeltBlockedUntil = 0;
    /** 本轮动作失败的原因（语料 result.reason 用；成功时为 null） */
    private static String lastFailureReason = null;

    /**
     * 上一轮动作的"待结算结果"。
     *
     * 🔴 为什么不在执行完立刻写 result：`walkTo` 只是**开始走**，位移发生在之后的 tick 里。
     *    执行完当场算 delta 永远是 0（实测：moved 全 0、到达率 0%），语义变成"动作被接受了"。
     *    正确做法：**下一轮决策时**结算上一轮动作的世界变化（位置/背包/到达），这才叫结果。
     */
    private static String pendingGoal = null;
    private static String pendingType = null;
    private static boolean pendingOk = false;
    private static String pendingReason = null;
    private static long pendingExecMs = 0;
    private static double pendingX = 0;
    private static double pendingZ = 0;
    private static Double pendingTargetX = null;
    private static Double pendingTargetZ = null;
    private static Map<String, Integer> pendingInv = null;

    /* ---------------------------------------------------- 闲逛（WANDER）--- */

    /**
     * 闲逛的**粘性目标**。
     *
     * 🔴 为什么必须有：旧版每次决策（500ms）都随机一个新目标、再跑一次 A*。
     *    目标到不了时 A* 最贵（跑满节点上限，实测 570ms），而单人世界里
     *    服务端 tick 和玩家的客户端在同一个 JVM —— 服务端一卡，玩家的移动
     *    （服务端权威）就延迟，表现就是「按键要按住一两秒角色才动」。
     *
     *    真人闲逛是「走到一个地方」，不是站在原地每秒抽风换目标。
     *    所以：选定一个目标 → 一直走到到/超时 → 才换下一个。
     */
    private static BlockPos wanderGoal = null;
    private static BlockPos exploreTarget = null;
    private static long wanderUntil = 0;
    private static int wanderFail = 0;
    private static long wanderPauseUntil = 0;

    /* ---------------------------------------------------- 探索未知 --- */

    /**
     * 朝"没去过的区块"走一段（用 Exploration 的已访问集合选方向）。
     * 不是新目标类型，只是给闲逛/探索提供方向；给 /dshmc explore 和自检复用。
     *
     * @return 是否成功开始一段路
     */
    public static boolean exploreUnknown(ServerPlayer p) {
        if (p == null || ServerActions.isWalking()) return false;
        ServerLevel level = (ServerLevel) p.level();
        AStar.Voxels vox = (x, y, z) -> ServerActions.idAt(level, new BlockPos(x, y, z));
        Exploration ex = Exploration.get();
        BlockPos base = p.blockPosition();
        BlockPos best = null;
        double bestScore = -1;
        boolean nearAllVisited = true;
        for (int pass = 0; pass < 2 && best == null; pass++) {
        int baseDist = pass == 0 ? 24 : 48;
        for (int deg = 0; deg < 360; deg += 30) {
            double rad = Math.toRadians(deg);
            int dist = baseDist + (Math.abs(deg * 7) % 3) * 8;   // 24/32/40 或 48/56/64
            int x = base.getX() + (int) Math.round(Math.cos(rad) * dist);
            int z = base.getZ() + (int) Math.round(Math.sin(rad) * dist);
            if (pass == 0 && !ex.isVisited(x >> 4, z >> 4)) nearAllVisited = false;
            if (pass == 0 && ex.isVisited(x >> 4, z >> 4)) continue;
            BlockPos feet = AStar.findFeet(vox, x, z, base.getY());
            if (feet == null || Math.abs(feet.getY() - base.getY()) > 3) continue;
            if (feet.distSqr(base) < 100) continue;
            // 倾向更近的未探索区块（近的成功率高、也像"顺路看看"）
            double score = 1000.0 / Math.max(1.0, Math.sqrt(feet.distSqr(base)));
            if (score > bestScore) {
                bestScore = score;
                best = feet;
            }
        }
        }
        if (best == null) return false;
        boolean ok = ServerActions.walkTo(p, best.getX(), best.getY(), best.getZ(), 192, 40);
        if (ok) {
            exploreTarget = best;
            Exploration.get().noteWaypoint(best.getX(), best.getZ(), "探索");
            Log.info("[EXPLORE] 去未探索区块 " + best.toShortString()
                    + "（已访问区块 " + ex.visitedCount() + "）");
        }
        return ok;
    }

    /* ---------------------------------------------------- 卡住自救 --- */

    /**
     * GOTO 连续找不到路时的自救。
     *
     * 🔴 实测：夜里 anchor_home 一直选 return_home，但 A* 从她所在的位置找不到去家的路
     *    （12ms 预算 + 地形），每轮 `no-path` → 整夜"想回家但走不动"。
     *    连续失败 3 次就先随机走开 8 格（换个出发点），再重试。
     */
    private static int gotoFails = 0;

    /* ------------------------------------------ 远距离返航分段 --- */

    /**
     * 2026-12-03：审计 #2 里 return_home 2 小时 122 次 no-path。
     *
     * 原因：Motive 的"回家"会给家坐标，执行层对 60+ 格的目标一次性跑 A*；
     * 30ms 预算搜不完 → 每轮失败 → 反复撞同一面墙。
     * 现在超过 {@link NightSafety#SAFE_LEG} 格就只走一段（≤24 格），
     * 到一段再算下一段；这段走不通就按 ±50°/±95°/140° 换落点，
     * 连续 3 次还不行再换起点（unstuckWalk）。
     */
    private static BlockPos homeLeg = null;
    /** 当前分段对应的最终目标（回家锚点可能变，变了就丢旧段） */
    private static int homeLegGoalX = Integer.MIN_VALUE;
    private static int homeLegGoalZ = Integer.MIN_VALUE;
    private static int homeLegFails = 0;
    private static long lastHomeLegLogAt = 0;

    /* ---------------------------------------------------- 捡掉落物 --- */

    // 捡掉落物的状态机在 brain/Pickup.java（自检场景也复用同一份代码）。

    private BrainRunner() {}

    /* ------------------------------------------------------------ 对外 --- */

    /** 人工介入：让决策机停手一段时间（你发指令时用） */
    public static void yieldToManual(int seconds) {
        manualUntil = System.currentTimeMillis() + seconds * 1000L;
    }

    public static Decide.Decision last() {
        return lastDecision;
    }

    public static String currentGoal() {
        return currentGoal;
    }

    /* ------------------------------------------------------------ tick --- */

    /** 自检期间暂停决策机（只停决策，不停假玩家 tick/状态机） */
    private static boolean paused = false;

    public static void setPaused(boolean v) {
        paused = v;
    }

    public static boolean isPaused() {
        return paused;
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post e) {
        try {
            // 🔴 非 bot 进程完全不跑决策机。
            if (!com.dshmc.bridge.Config.ACTIVE) return;
            var cfg = com.dshmc.config.UserConfig.get();
            if (!cfg.brain.enabled) return;
            ServerPlayer p = FakePlayer.current();
            if (p == null || p.isRemoved() || p.level() == null) return;

            long now = System.currentTimeMillis();
            // 探索记忆：每 10 秒记一次所在区块，每分钟落盘（失败不影响决策）
            try {
                if (now - lastExploreNote > 10_000) {
                    lastExploreNote = now;
                    Exploration.get().noteChunk(p.getBlockX() >> 4, p.getBlockZ() >> 4);
                }
                if (now - lastExploreSave > 60_000) {
                    lastExploreSave = now;
                    Exploration.get().save(exploredPath());
                }
            } catch (Throwable t) {
                Log.warn("[EXPLORE] 记录失败：" + t);
            }

            // 🔴 死了必须自己重生：服务端的假玩家不会点"重生"按钮。
            //    旧版自动重生写在**客户端**执行器里，专用服上没有客户端 →
            //    她死亡后永久停在 hp=0，而决策机还在跑（critical_hp 每 500ms 触发一次）。
            //    实测 MCS 上 27 分钟里 185 次 FLEE、人没动。重生不属于"人工优先"，放在最前。
            // 重生无敌到期：恢复可受伤
            if (respawnInvulnUntil > 0 && now >= respawnInvulnUntil) {
                respawnInvulnUntil = 0;
                p.setInvulnerable(false);
            }

            if (p.isDeadOrDying()) {
                if (cfg.behavior.autoRespawn && now - lastRespawnAt > 3000) {
                    lastRespawnAt = now;
                    long nowDeath = System.currentTimeMillis();
                    if (nowDeath - lastDeathAt <= 120_000L) deathStreak++;
                    else deathStreak = 1;
                    lastDeathAt = nowDeath;
                    // M1 审计归因：记录死亡来源（Phantom/Zombie/Skeleton/...），旧版只有"死了"没有原因。
                    try {
                        var src = p.getLastDamageSource();
                        String cause = src == null ? "unknown" : src.getMsgId();
                        lastDeathCause = cause;
                        Log.info("[DEATH] cause=" + cause + " pos=" + p.getBlockX()
                                + "," + p.getBlockY() + "," + p.getBlockZ()
                                + " streak=" + deathStreak);
                    } catch (Throwable ignored) {
                    }
                    try {
                        // 服务端假玩家没有"重生"按钮，也**不能**走 PlayerList.respawn：
                        // 那条路会 new 一个普通 ServerPlayer，我们的 FakePlayer 子类、
                        // current 引用、tick() 重写全丢。原地复活更稳：
                        // 血量/饥饿/姿势/死亡计时复位，人还在原来的位置。
                        // 记下死亡点（K3）：以后她"记得自己死过哪" 
                        Memory.get().noteDeath(p.getBlockX(), p.getBlockY(), p.getBlockZ());
                        p.setHealth(p.getMaxHealth());
                        p.getFoodData().setFoodLevel(20);
                        p.getFoodData().setSaturation(5f);
                        p.deathTime = 0;
                        p.setPose(net.minecraft.world.entity.Pose.STANDING);
                        p.clearFire();
                        p.setDeltaMovement(0, 0, 0);
                        ServerActions.stop(p);
                        Pickup.get().reset();
                        // 🔴 死亡循环（23:47 MCS 实测：20 分钟 12 次）：
                        //    重生点正好是怪群，复活 → 立刻被打 → 再死。给 4s 无敌 + 立刻逃离威胁。
                        p.setInvulnerable(true);
                        respawnInvulnUntil = now + 8000;
                        net.minecraft.world.entity.Entity threat = nearest(p,
                                (net.minecraft.server.level.ServerLevel) p.level(),
                                net.minecraft.world.entity.monster.Monster.class, 24);
                        if (threat != null) {
                            // 重生点被怪围：先尝试逃跑；跑不掉就换到远一点的安全落点（并把家挪过去）
                            boolean fled = ServerActions.fleeFrom(p, threat);
                            if (!fled) {
                                BlockPos safe = ServerActions.findSafeSpot(p, 40);
                                if (safe != null) {
                                    BlockPos old = p.blockPosition();
                                    p.teleportTo(safe.getX() + 0.5, safe.getY(),
                                            safe.getZ() + 0.5);
                                    p.setDeltaMovement(0, 0, 0);
                                    ServerActions.stop(p);
                                    try {
                                        var home = com.dshmc.brain.MotiveStore.get().homeAnchor();
                                        if (home != null && home.x() == old.getX()
                                                && home.z() == old.getZ()) {
                                            com.dshmc.brain.MotiveStore.get().setHome(
                                                    safe.getX(), safe.getY(), safe.getZ());
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                    Log.info("[RESPAWN] 重生点被怪围，换到安全点 " + safe.toShortString());
                                } else {
                                    Log.info("[RESPAWN] 重生点有怪，没找到安全点（无敌 8s）");
                                }
                            } else {
                                Log.info("[RESPAWN] 重生点有怪（" + threat.getType().getDescriptionId()
                                        + "），先撤");
                            }
                        }
                        // 2026-12-02：120s 内第二次死亡 = 死亡循环，不再只靠“先撤”赌运气；
                        // 强制换一个 64 格内、20 格无怪的安全点，并把家挪过去。
                        // 2026-12-03：夜里优先换到**有顶**的安全点（树冠/建筑/山体），
                        // 原开阔点哪怕 A* 判定"安全"也没有遮拦，幻翼会继续收人头。
                        if (deathStreak >= 2) {
                            boolean nightNow = isNightNow(p);
                            BlockPos cover = nightNow
                                    ? com.dshmc.server.NightShelter.findCoveredSpot(
                                            (net.minecraft.server.level.ServerLevel) p.level(),
                                            p.blockPosition(), 64)
                                    : null;
                            BlockPos safe = cover != null ? cover : ServerActions.findSafeSpot(p, 64);
                            boolean farEnough = cover != null
                                    || (safe != null && p.blockPosition().distSqr(safe) > 64);
                            if (safe != null && farEnough) {
                                p.teleportTo(safe.getX() + 0.5, safe.getY(), safe.getZ() + 0.5);
                                p.setDeltaMovement(0, 0, 0);
                                ServerActions.stop(p);
                                try {
                                    com.dshmc.brain.MotiveStore.get().setHome(
                                            safe.getX(), safe.getY(), safe.getZ());
                                } catch (Throwable ignored) {
                                }
                                Log.info("[RESPAWN] 120s 内连续死亡 " + deathStreak
                                        + " 次 → 强制换安全点 " + safe.toShortString()
                                        + (cover != null ? "（夜间有顶掩体）" : ""));
                            } else if (safe == null) {
                                Log.info("[RESPAWN] 120s 内连续死亡 " + deathStreak
                                        + " 次，但 64 格内没找到安全点（无敌 8s）");
                            }
                        }
                        // 死亡掉落：记下死亡点，白天/安全时回去捡装备（掉落物 5 分钟后消失）
                        try {
                            var death = com.dshmc.brain.Memory.get().lastDeath();
                            if (death != null) {
                                boolean nearHostile = nearest(p,
                                        (net.minecraft.server.level.ServerLevel) p.level(),
                                        net.minecraft.world.entity.monster.Monster.class, 16) != null;
                                double d2 = p.blockPosition().distSqr(
                                        new BlockPos(death.x(), death.y(), death.z()));
                                if (!nearHostile && d2 <= 64 * 64) {
                                    startRecover(death.x(), death.y(), death.z());
                                    Log.info("[RESPAWN] 记下死亡点，回去捡装备 "
                                            + death.x() + "," + death.z());
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        com.dshmc.brain.Mood.onDeath();
                        Log.info("[RESPAWN] 角色死亡 → 原地复活 hp=" + p.getHealth());
                        JsonObject ev = new JsonObject();
                        ev.addProperty("hp", p.getHealth());
                        ev.addProperty("cause", lastDeathCause);
                        Trace.event("respawn", ev);
                    } catch (Throwable t) {
                        Log.warn("[RESPAWN] 复活失败：" + t);
                    }
                }
                return;
            }

            if (now < manualUntil) return;      // 人工优先
            if (now < nextTickAt) return;
            nextTickAt = now + Math.max(100, cfg.brain.tickMs);

            double idleSecs = (now - lastProductiveAt) / 1000.0;
            // 先结算上一轮动作（位移/背包/到达都在这一瞬间才看得见）
            flushPendingResult(p);
            long tSnap0 = System.nanoTime();
            Feature f = Snapshot.read(p, idleSecs, new LinkedHashMap<>(FAILED));
            long tDec0 = System.nanoTime();

            // 动机层输入：anchor 距离/受威胁、法典、执念（不进效用求和）
            Motive.Input motive = buildMotiveInput(p, f);

            // 🔴 自检期间暂停决策机（否则每个场景会被脑的 GOTO/WANDER 抢路，状态机永远走不动）
            if (paused) return;
            purgeExpiredBackoffs(now);
            // 被动维护：夜里跟着人时，玩家附近没光就补火把
            if (now >= nextTorchAt) {
                nextTorchAt = now + 8_000;
                try {
                    torchNearPlayer(p, now);
                } catch (Throwable ignored) {
                }
            }
            // 被动维护：有甲就穿（死亡会掉装备，复活后要重新穿）
            if (now >= nextEquipCheck) {
                nextEquipCheck = now + 30_000;
                try {
                    com.dshmc.server.ServerInteract.equipArmor(p);
                } catch (Throwable ignored) {
                }
            }
            // 陪伴第二课：展示完把手上的东西换回去
            if (showUntil > 0 && now > showUntil) {
                if (showPrevSlot >= 0 && showPrevSlot < 9) p.getInventory().selected = showPrevSlot;
                showUntil = 0;
                showItem = null;
                showPrevSlot = -1;
            }
            // 情绪：受伤 → 害怕；玩家远近 → 开心/孤单；每次决策轻微衰减
            double hpNow = f == null ? p.getHealth() : f.hp();
            if (lastHp >= 0 && hpNow < lastHp - 0.5) {
                com.dshmc.brain.Mood.onHurt();
            }
            lastHp = hpNow;
            com.dshmc.brain.Mood.decay();
            if (now >= nextMoodCheck) {
                nextMoodCheck = now + 10_000;
                var human = com.dshmc.server.ServerInteract.nearestPlayer(p, 24);
                if (human != null) {
                    lastPlayerSeenAt = now;
                    com.dshmc.brain.Mood.onPlayerNear();
                } else if (lastPlayerSeenAt > 0) {
                    com.dshmc.brain.Mood.onPlayerFar(now - lastPlayerSeenAt);
                }
            }
            Decide.Decision d;
            Decide.Decision sleepD = sleepIfNeeded(p, now, f);
            Decide.Decision storeD = storeIfNeeded(p, now);
            Decide.Decision farmD = farmIfNeeded(p, now);
            Decide.Decision lightD = lightIfNeeded(p, now, f);
            Decide.Decision swordD = craftSwordIfNeeded(p, now);
            Decide.Decision recoverD = recoverIfNeeded(p, now);
            Decide.Decision followD = followIfNeeded(p, now);
            Decide.Decision nightShelterD = nightShelterIfNeeded(p, now, f);
            Decide.Decision campD = campIfNeeded(p, now);
            Decide.Decision cookD = cookIfNeeded(p, now);
            Set<String> blockedNow = BLOCKED;
            if (now < smeltBlockedUntil) {
                blockedNow = new LinkedHashSet<>(BLOCKED);
                blockedNow.add("smelt");
            }
            if (sleepD != null) {
                d = sleepD;
            } else if (storeD != null) {
                d = storeD;
            } else if (lightD != null) {
                d = lightD;
            } else if (swordD != null) {
                d = swordD;
            } else if (recoverD != null) {
                d = recoverD;
            } else if (followD != null) {
                d = followD;
            } else if (nightShelterD != null) {
                d = nightShelterD;
            } else if (campD != null) {
                d = campD;
            } else if (cookD != null) {
                d = cookD;
            } else if (farmD != null) {
                d = farmD;
            } else {
                try {
                    // 日程时段影响目标层权重（夜里下矿 ×0.5、白天优先目标 ×1.25）
                    Schedule.Phase phase = Schedule.phaseOf(((ServerLevel) p.level()).getDayTime() % 24000L);
                    d = Decide.decide(f, Goals.DEFAULT_WEIGHTS, currentGoal, 0.15, blockedNow, motive,
                        now - goalSince, com.dshmc.config.UserConfig.get().behavior.minCommitMs,
                        phase);
                } catch (Throwable t) {
                    Log.warn("决策异常（继续用上一个目标）：" + t);
                    return;
                }
                // 陪伴第一课：她闲着、玩家在附近时，注意到人（不写台词，只转向/走近）
                Decide.Decision socialD = socialIfNeeded(p, now, d);
                if (socialD != null) d = socialD;
            }
            long tDec1 = System.nanoTime();
            lastDecision = d;
            if (!d.goal().equals(currentGoal)) goalSince = now;
            currentGoal = d.goal();

            // 语料：决策
            // M4 混合策略：仅 goal=survive 且策略启用时，用模型动作替换（白名单动作，失败回退规则）
        if ("survive".equals(d.goal()) && com.dshmc.server.PolicyRuntime.get().isEnabled()) {
            String pred = com.dshmc.server.PolicyRuntime.get().predict(f.toMap());
            com.dshmc.brain.Action pa = policyAction(pred);
            if (pa != null) {
                d = new Decide.Decision(d.kind(), "policy:hybrid:" + pred, d.goal(), d.reflex(),
                        pa, "policy", d.scores(), d.switched(), "policy", pred);
                Log.info("[POLICY] survive → 模型动作 " + pred);
            }
        }
        Trace.decision(p, f, d);
            // 执念进度（用当前世界状态推进；完成时写事件）
            updateObsessions(p, motive);
            if (now - lastBeatAt >= Math.max(1, cfg.debug.traceBeatSec) * 1000L) {
                lastBeatAt = now;
                Trace.beat(p, currentGoal);
            }

            if (cfg.debug.dumpDecisions) {
                Log.info("决策 " + d.kind() + " rule=" + d.rule() + " goal=" + d.goal()
                        + (d.action() == null ? "" : " action=" + d.action().type())
                        + " basis=" + d.basis() + (d.ref() == null ? "" : " ref=" + d.ref()));
            }
            if ("idle".equals(d.kind()) || "escalate".equals(d.kind())) { // 没有本地动作可做
                logSlowTick(tSnap0, tDec0, tDec1, tDec1);
                return;
            }

            // 语料：结果在**下一轮决策**时结算（见 flushPendingResult）
            Map<String, Integer> invBefore = Trace.invCounts(p);
            long tExec0 = System.nanoTime();
            boolean ok = execute(p, d.action());
            long tExec1 = System.nanoTime();
            logSlowTick(tSnap0, tDec0, tDec1, tExec1);
            pendingGoal = d.goal();
            pendingType = d.action() == null ? null : d.action().type();
            pendingOk = ok;
            pendingReason = ok ? null : (lastFailureReason == null ? "unknown" : lastFailureReason);
            pendingExecMs = (tExec1 - tExec0) / 1_000_000;
            pendingX = p.getX();
            pendingZ = p.getZ();
            pendingTargetX = d.action() == null ? null : d.action().x();
            pendingTargetZ = d.action() == null ? null : d.action().z();
            pendingInv = invBefore;
            if (ok) {
                lastProductiveAt = System.currentTimeMillis();
                actionFailStreak = 0;
                if (d.goal() != null) FAILED.remove(d.goal());
            } else {
                actionFailStreak++;
                if (d.goal() != null) {
                    int n = FAILED.merge(d.goal(), 1, Integer::sum);
                    // 连续失败到上限就退避，避免反复撞同一面墙
                    if (n >= cfg.brain.failLimit) {
                        long backoff = backoffMs(n - cfg.brain.failLimit);
                        BLOCKED.add(d.goal());
                        BLOCKED_UNTIL.put(d.goal(), now + backoff);
                        Log.info("目标 " + d.goal() + " 连续失败 " + n + " 次，退避 "
                                + (backoff / 1000) + "s（到点自动解除）");
                    }
                }
            }
            // 退避按目标到期解除（见 purgeExpiredBackoffs；不要整表清空：会放过还在失败的目标）

        } catch (Throwable t) {
            // 🔴 绝不能把服务端带崩
            Log.warn("决策机异常，本轮跳过：" + t);
        }
    }

    /* -------------------------------------------------------- 动作执行 --- */

    /**
     * 慢的一轮必须留下日志。
     *
     * 单人世界里服务端 tick 和玩家客户端同一个 JVM，任何一次几十毫秒的
     * 同步工作都直接变成玩家的操作延迟 —— 这类问题不能靠"没报错"推断正常。
     */
    /** 退避时长：10s 起，每多失败一轮翻倍，封顶 120s */
    private static long backoffMs(int over) {
        long ms = 10_000L << Math.min(Math.max(over, 0), 3);
        return Math.min(ms, 120_000L);
    }

    /** 到期解除退避（每轮决策前清一次） */
    private static void purgeExpiredBackoffs(long now) {
        for (Map.Entry<String, Long> e : BLOCKED_UNTIL.entrySet()) {
            if (e.getValue() <= now) {
                BLOCKED.remove(e.getKey());
                BLOCKED_UNTIL.remove(e.getKey());
            }
        }
    }

    private static void logSlowTick(long t0, long tDec0, long tDec1, long tEnd) {
        long total = (tEnd - t0) / 1_000_000;
        if (total < 15) return;
        Log.warn("[COST] 本轮 " + total + "ms（快照 " + (tDec0 - t0) / 1_000_000
                + "ms / 决策 " + (tDec1 - tDec0) / 1_000_000
                + "ms / 执行 " + (tEnd - tDec1) / 1_000_000 + "ms）");
    }

    /** @return 有没有真的做成（看世界变化，不看返回值） */
    /** 策略输出 → 白名单动作；不认识的返回 null（回退规则） */
    private static Action policyAction(String label) {
        if (label == null) return null;
        return switch (label) {
            case "ATTACK" -> Action.attack();
            case "EAT" -> Action.eat();
            case "FLEE" -> Action.flee("policy");
            case "IDLE" -> Action.idle();
            default -> null;
        };
    }

    private static boolean execute(ServerPlayer p, Action a) {
        lastFailureReason = null;
        if (a == null) { Log.info("[EXEC] action=null"); return fail("null-action"); }
        // 除了"SIT_WITH"，其它动作都要取消蹲姿
        if (!"SIT_WITH".equals(a.type())) p.setShiftKeyDown(false);
        Log.info("[EXEC] type=" + a.type() + " kind=" + a.kind());
        ServerLevel level = (ServerLevel) p.level();

        // 熔炼状态机（跨多 tick）优先推进
        if (Smelt.get().isBusy()) {
            Smelt.get().tick(p);
            return true;
        }

        // 🔴 捡掉落物优先于一切：地上那件东西 5 分钟就没了，而目标每 500ms 会变。
        if (Pickup.get().isBusy()) {
            int r = Pickup.get().tick(p);
            if (r >= 0) return r > 0;
        }
        switch (a.type()) {
            case "GATHER": {
                String kind = a.kind() == null ? "stone" : a.kind();
                BlockPos target = findBlock(p, level, kind, 12);
                if (target == null) {
                    // 🔴 附近没有就**走出去找**，不要原地失败：
                    //    旧版 return false → 目标屏蔽 → 只剩 WANDER，永远拿不到资源。
                    // K3：记忆里记过这种资源 → 先去那边，而不是盲目 24 格探索
                    BlockPos remembered = Memory.get().nearestResource(p, kind, 96);
                    if (remembered != null) {
                        BlockPos stand = standSpotNextTo(level, remembered);
                        if (stand != null) {
                            Log.info("[GATHER] 附近没有 " + kind + "，按记忆去 "
                                    + remembered.toShortString());
                            boolean went = ServerActions.walkTo(p, stand.getX(), stand.getY(),
                                    stand.getZ(), 128);
                            if (went) return true;
                        }
                    }
                    Log.info("附近没找到 " + kind + "，尝试走出去找");
                    boolean ex = exploreFor(p);
                    return ex ? true : fail("explore-no-path");
                }
                double dist = Math.sqrt(target.distToCenterSqr(p.getEyePosition()));
                // 🔴 4.0 太宽松：3.9 格看着"够得着"，实际 destroyBlock 会因为超出
                //    服务端交互距离而**静默失败**（返回 false，没有任何日志）。
                //    实测：她一直在原地"挖"一个 3.9 格外的原木，walking 始终 false。
                //    收紧到 2.8：够不着就先走过去。
                if (dist > 2.8) {
                    // 🔴 不能直接走到方块所在的那一列：AStar.findFeet 扫的是**同一列**，
                    //    树干那列往上是树冠 —— 它找到的可站立点是**树顶**（实测 dy=10）。
                    //    正确做法：先找方块**旁边**的站立点，再走过去。
                    BlockPos stand = standSpotNextTo(level, target);
                    if (stand == null) return fail("no-stand-spot");
                    // 🔴 必须把"走没走过去"如实返回。以前无条件 return true，
                    //    于是"找不到路"也被算成在做 —— 决策机以为一切正常，
                    //    实际上每 500ms 重规划一次、人一步不动，目标永远不进退避。
                    boolean went = ServerActions.walkTo(p, stand.getX(), stand.getY(),
                            stand.getZ(), 128);
                    return went ? true : fail("no-path");
                }
                // 🔴 石头/矿没有镐不掉落（挖了等于白挖）：有镐就先换到手上，没镐直接失败
                if (needsPickaxe(kind)) {
                    String pick = firstPickaxe(p);
                    if (pick == null) return fail("no-pickaxe");
                    com.dshmc.server.ServerInteract.holdBlock(p, pick);
                }
                int before = countOf(p, kind);
                boolean dug = ServerActions.dig(p, target);
                // 诊断：挖的结果必须可见。以前失败了什么都不记，
                // 表现是"决策一直在选 gather_wood 但人不动、背包不变"，无从查起。
                Log.info("[GATHER] " + kind + " @" + target.toShortString()
                        + " dist=" + String.format("%.1f", dist)
                        + " dug=" + dug + " before=" + before
                        + " after=" + countOf(p, kind));
                if (!dug) return fail("dig-failed");
                // K3：记住这片有这种资源（以后找同类资源不用瞎逛）
                Memory.get().noteResource(target, kind);
                // 陪伴第二课：挖到矿石时留一个"想给他看"的念头
                String showable = showableOf(kind);
                if (showable != null) showItem = showable;
                // 🔴 砍完要去**捡**：destroyBlock 只把物品丢在地上（ItemEntity），
                //    她站在 2 格外不会自动进背包。实测 dug=true 但 before/after 都是 0，
                //    于是"砍树"永远不产出木头，整条生产链卡在第一步。
                if (countOf(p, kind) <= before) {
                    var drop = Pickup.nearestItem(p, 8);
                    if (drop != null) {
                        double dd = Math.sqrt(drop.distanceToSqr(p));
                        Log.info("[DROP] found @"
                                + (int) drop.getX() + "," + (int) drop.getY() + "," + (int) drop.getZ()
                                + " dist=" + String.format("%.1f", dd)
                                + " item=" + drop.getName().getString());
                        // 🔴 交给独立的拾取状态机：它下一轮决策仍然优先，直到真正
                        //     进背包/超时。以前只走一步就把控制权还给"砍下一棵树"。
                        Pickup.get().start(p, drop);
                        return true;
                    }
                    // 🔴 找不到掉落物时，把附近 8 格内**所有实体**列出来。
                    //    不然"没有掉落物"和"掉落物叫别的名字/在别的位置"分不清。
                    dumpNearbyEntities(p, level, 8);
                    Log.info("[DROP] 附近 8 格内没有掉落物（背包 " + countOf(p, kind) + "）");
                }
                return countOf(p, kind) > before ? true : fail("no-drop");
            }
            case "ASSIST": {
                var other = com.dshmc.server.ServerInteract.nearestPlayer(p, 24);
                if (other == null) return fail("no-player");
                var mob = nearest(p, level, Monster.class, 16);
                if (mob == null) return fail("no-target");
                if (mob.distanceToSqr(p) > 10.24) {
                    boolean went = ServerActions.walkTo(p, (int) mob.getX(), (int) mob.getY(),
                            (int) mob.getZ(), 64);
                    return went ? true : fail("no-path");
                }
                if (!p.hasLineOfSight(mob)) return fail("no-los");
                int atk = com.dshmc.server.Combat.attackPaced(p, mob);
                if (atk == 0) {
                    com.dshmc.server.Combat.retreatStep(p, mob);
                    return true;
                }
                return atk > 0 ? true : fail("attack-failed");
            }
            case "ATTACK": {
                // 武器：剑 > 斧 > 空手（Combat 里统一表）
                String weapon = com.dshmc.server.Combat.equipBest(p);
                Entity t = nearest(p, level, Monster.class, 6);
                if (t == null) t = nearest(p, level, net.minecraft.world.entity.Mob.class, 6);
                if (t == null) return fail("no-target");
                // 🔴 苦力怕：源码 SwellGoal 里，膨胀开始后只有 >7 格或断视线才会降温；
                //    "退 2 格"没有用，必须撤到 10 格（creeperDanger 里留的余量）。
                if (t instanceof net.minecraft.world.entity.monster.Creeper creeper) {
                    if (com.dshmc.server.Combat.creeperDanger(
                            creeper.getSwellDir(), creeper.distanceToSqr(p))) {
                        boolean fled = ServerActions.fleeFrom(p, creeper);
                        return fled ? true : fail("creeper-retreat-failed");
                    }
                }
                // 🔴 以前隔着墙/在 5 格外也"空挥"：attack() 返回 true，语料里 survive 刷了 6 万次。
                //    先看视线与距离：够不着就走近，没视线就换目标。
                if (t.distanceToSqr(p) > 10.24) {           // >3.2 格
                    boolean went = ServerActions.walkTo(p, (int) t.getX(), (int) t.getY(),
                            (int) t.getZ(), 64);
                    return went ? true : fail("no-path");
                }
                if (!p.hasLineOfSight(t)) return fail("no-los");
                // 人类会等攻击冷却满了再砍（剑 1.6 攻速 ≈0.62s）；没满就继续等/贴住
                int atk = com.dshmc.server.Combat.attackPaced(p, t);
                if (atk == 0) {
                    // 冷却没好、近战怪又贴脸：后撤 2 格等冷却（人类不会站桩挨打）
                    if (com.dshmc.server.Combat.shouldKite(p, t)
                            && com.dshmc.server.Combat.retreatStep(p, t)) {
                        Log.info("[COMBAT] kite 等冷却 进度="
                                + String.format("%.2f", com.dshmc.server.Combat.progress(p)));
                    }
                    return true;                     // 等冷却，不算失败
                }
                if (atk < 0) return fail("attack-failed");
                Log.info("[COMBAT] 武器=" + (weapon == null ? "fist" : weapon)
                        + " 进度=" + String.format("%.2f", com.dshmc.server.Combat.progress(p))
                        + " 目标=" + t.getType().getDescriptionId());
                return true;
            }
            case "HUNT": {
                // 缺床/羊毛时优先杀羊（羊毛能做床）
                boolean needWool = com.dshmc.server.ServerInteract.countItemEnding(p, "_wool") < 3
                        && com.dshmc.server.ServerInteract.countItemEnding(p, "_bed") < 1;
                Entity sheep = needWool
                        ? nearest(p, level, net.minecraft.world.entity.animal.Sheep.class, 32)
                        : null;
                Entity t = sheep != null ? sheep : nearest(p, level, Animal.class, 24);
                // 🔴 审计：get_food 36 次 no-animal（夜里/水边附近没动物）。先扩到 48 格再判失败。
                if (t == null) t = nearest(p, level, Animal.class, 48);
                if (t == null) return fail("no-animal");
                if (t.distanceToSqr(p) > 9) {
                    boolean went = ServerActions.walkTo(p, (int) t.getX(), (int) t.getY(),
                            (int) t.getZ(), 128);
                    return went ? true : fail("no-path");
                }
                int atk = com.dshmc.server.Combat.attackPaced(p, t);
                if (atk == 0) return true;
                return atk > 0 ? true : fail("attack-failed");
            }
            case "COOK": {
                String raw = null;
                for (String meat : new String[]{"beef", "porkchop", "mutton", "chicken", "rabbit"}) {
                    if (com.dshmc.server.ServerInteract.countItemBare(p, meat) > 0) {
                        raw = meat;
                        break;
                    }
                }
                if (raw == null) return fail("no-raw-meat");
                int n = Math.min(3, com.dshmc.server.ServerInteract.countItemBare(p, raw));
                boolean ok = com.dshmc.brain.Smelt.get().start(p,
                        com.dshmc.brain.Plan.SMELT.get(raw), n);
                return ok ? true : fail("cook-start-failed");
            }
            case "CAMP": {
                boolean ok = com.dshmc.server.BaseCamp.get().start(p);
                return ok ? true : fail("camp-start-failed");
            }
            case "LIGHT": {
                // 人在附近：在人周围点灯（他不盖房，但夜里要有光）；否则照旧给家点灯
                var human = com.dshmc.server.ServerInteract.nearestPlayer(p, 32);
                boolean ok = human != null
                        ? com.dshmc.server.HomeLight.get().startAround(p, human.blockPosition())
                        : com.dshmc.server.HomeLight.get().start(p);
                return ok ? true : fail("light-start-failed");
            }
            case "BUILD_HOME": {
                boolean ok = com.dshmc.server.HouseBuilder.get().start(p);
                return ok ? true : fail("house-start-failed");
            }
            case "GOTO": {
                if (a.x() == null || a.z() == null) return fail("bad-target");
                int gx = a.x().intValue();
                int gz = a.z().intValue();
                int px = p.getBlockX();
                int pz = p.getBlockZ();
                double dist = Math.hypot(gx - px, gz - pz);
                // 🔴 远目标不要一次性整段 A*（审计 #2：return_home 122 次 no-path）。
                //    超过 24 格只走"离目标 24 格以内"的一段落点；到一段再算下一段。
                boolean far = dist > NightSafety.SAFE_LEG;
                int tx = gx, tz = gz;
                if (far) {
                    boolean sameGoal = homeLegGoalX == gx && homeLegGoalZ == gz;
                    boolean reachedLeg = sameGoal && homeLeg != null
                            && Math.hypot(px - homeLeg.getX(), pz - homeLeg.getZ()) <= 3.0;
                    if (homeLeg == null || !sameGoal || reachedLeg) {
                        if (reachedLeg) homeLegFails = 0; // 到段了：重新从"直走"开始
                        int[] leg = NightSafety.legTarget(px, pz, gx, gz,
                                NightSafety.SAFE_LEG, homeLegFails);
                        homeLeg = new BlockPos(leg[0], (int) p.getY(), leg[1]);
                        homeLegGoalX = gx;
                        homeLegGoalZ = gz;
                    }
                    tx = homeLeg.getX();
                    tz = homeLeg.getZ();
                } else {
                    homeLeg = null;
                    homeLegGoalX = Integer.MIN_VALUE;
                    homeLegGoalZ = Integer.MIN_VALUE;
                }
                int legDist = (int) Math.ceil(Math.hypot(tx - px, tz - pz));
                // 🔴 目标 y 不能直接用她当前 y：legTarget 只给 x/z，山坡/坎上会拿原 y 去 A*，
                //    永远 no-path（审计 #2/#4 return_home 的主要来源）。先取目标列的地面高度。
                int ty = groundYAt(p, tx, tz, (int) p.getY());
                // 分段后每段 ≤24 格：20ms 足够；直线目标 15ms（跟原来的口径接近）
                long budget = legDist > 20 ? 22 : 15;
                boolean went = ServerActions.walkTo(p, tx, ty, tz,
                        far ? 128 : 256, budget);
                if (went) {
                    gotoFails = 0;
                    if (far) {
                        long nowLog = System.currentTimeMillis();
                        if (nowLog - lastHomeLegLogAt > 5000) {
                            lastHomeLegLogAt = nowLog;
                            Log.info("[HOME] 离家 " + (int) Math.ceil(dist) + " 格 → 本段落点 "
                                    + tx + "," + tz + "（失败 " + homeLegFails + " 次后换角度）");
                        }
                    }
                    return true;
                }
                gotoFails++;
                if (far) {
                    // 这一段走不通：换角度绕行（±50°/±95°/140°），不再整段重试
                    homeLegFails++;
                    homeLeg = null;
                }
                if (gotoFails >= 3) {
                    gotoFails = 0;
                    boolean moved = unstuckWalk(p);
                    Log.info("[UNSTUCK] 连续 3 次走不到目标，先换位置（unstuck=" + moved + "）");
                    return moved ? true : fail("no-path-unstuck");
                }
                return fail("no-path");
            }
            case "WANDER": {
                long nowMs = System.currentTimeMillis();
                if (nowMs < wanderPauseUntil) return true;
                if (nowMs < wanderRestUntil) return true;   // 到了目的地，站一会儿看看四周
                // 已经有别的路在走（回家/采集）→ 不要抢
                if (ServerActions.isWalking()) return true;
                // 上一段走完了：站 2~5 秒再继续（真人散步不会每 0.5 秒换方向）
                if (wanderLegTarget != null) {
                    boolean moved = wanderLegStart == null
                            || p.blockPosition().distSqr(wanderLegStart) >= 1;
                    wanderLegTarget = null;
                    wanderLegStart = null;
                    if (moved) {
                        wanderStuck = 0;
                    } else {
                        wanderStuck++;
                        if (wanderStuck >= 3) {
                            wanderStuck = 0;
                            if (tryWanderUnstick(p)) {
                                Log.info("[WANDER] 连续走不动 → 自救（垫高/挖开）");
                            }
                        }
                    }
                    wanderRestUntil = nowMs + 2000 + RNG.nextInt(3000);
                    return true;
                }
                // 选这一段的方向：70% 顺着上一段（继续往那边走），30% 转向
                double ang;
                if (Double.isNaN(wanderHeading)) {
                    ang = RNG.nextDouble() * Math.PI * 2;
                } else {
                    double turn = RNG.nextDouble() < 0.7
                            ? (RNG.nextDouble() - 0.5) * (Math.PI / 3)   // ±30°
                            : (RNG.nextDouble() < 0.5 ? 1 : -1) * (Math.PI * (0.35 + RNG.nextDouble() * 0.3));
                    ang = wanderHeading + turn;
                }
                // 每段 15~35 格：走得到、又看得出"去了个地方"。
                // 🔴 2026-12-01 线上实测：夜里从 20,66,-19 出发的 30~35 格 A* 连续超 30ms 预算，
                //    10 分钟 89 次 no-path（同一个起点反复失败）。夜里先走近的、失败两次更近，
                //    再不行就安静站一会儿 —— 人夜里也不会一直往远处硬走。
                boolean night = Schedule.phaseOf(level.getDayTime() % 24000L)
                        == Schedule.Phase.NIGHT;
                int dist = night ? (5 + RNG.nextInt(6)) : (15 + RNG.nextInt(21));
                if (wanderFail >= 2) dist = 4 + RNG.nextInt(4);
                BlockPos target = null;
                BlockPos fallback = null;
                for (int attempt = 0; attempt < 3 && target == null; attempt++) {
                    int dx = (int) Math.round(Math.cos(ang) * dist);
                    int dz = (int) Math.round(Math.sin(ang) * dist);
                    BlockPos rough = new BlockPos((int) p.getX() + dx, (int) p.getY(),
                            (int) p.getZ() + dz);
                    BlockPos feet = com.dshmc.bridge.AStar.findFeet(
                            (x, y, z) -> ServerActions.idAt(level, new BlockPos(x, y, z)),
                            rough.getX(), rough.getZ(), p.blockPosition().getY());
                    if (feet != null && Math.abs(feet.getY() - p.blockPosition().getY()) <= 2
                            && feet.distSqr(p.blockPosition()) > 25) {
                        // 优先挑没去过的区块：探索记忆真的影响脚步（否则 visited 只是记录）
                        if (Exploration.get().isVisited(feet.getX() >> 4, feet.getZ() >> 4)) {
                            if (fallback == null) fallback = feet;
                        } else {
                            target = feet;
                        }
                    } else {
                        ang += (RNG.nextDouble() - 0.5) * 1.2;
                    }
                }
                if (target == null) target = fallback;
                if (target == null) {
                    // 2026-12-02：以前这里只会暂停 20~30s，永远不触发自救；
                    // 1×1 井/封闭角落会永久卡死。连续两轮选不出目标 → 垫高/挖开/换安全点。
                    if (wanderNoTargetStep(p)) {
                        Log.info("[WANDER] 连续选不出目标 → 自救（垫高/挖开/换安全点）");
                        return true;
                    }
                    wanderFail++;
                    // 走不到就别每 500ms 重试一次最贵的 A*：安静站 20~30 秒再试
                    if (wanderFail >= 3) {
                        wanderFail = 0;
                        wanderPauseUntil = nowMs + 20000 + RNG.nextInt(10000);
                        Log.info("[WANDER] 附近没有可达目标，原地待一会儿");
                    }
                    return true;
                }
                wanderNoTarget = 0;
                boolean ok = ServerActions.walkTo(p, target.getX(), target.getY(),
                        target.getZ(), 192, 30);
                if (ok) {
                    wanderNoTarget = 0;
                    wanderHeading = ang;
                    wanderGoal = target;
                    wanderLegTarget = target;
                    wanderLegStart = p.blockPosition();
                    wanderUntil = nowMs + 20000;
                    wanderFail = 0;
                    Log.info("[WANDER] 去 " + target.getX() + "," + target.getZ()
                            + "（" + dist + " 格，方向 " + Math.round(Math.toDegrees(ang)) + "°）");
                } else {
                    wanderFail++;
                    if (wanderFail >= 3) {
                        wanderFail = 0;
                        wanderPauseUntil = nowMs + 4000;
                        Log.info("闲逛连续走不动 → 原地待 4 秒");
                    }
                }
                return ok ? true : fail("no-path");
            }
            case "MINE": {
                String ore = a.item() == null ? "iron_ore" : a.item();
                int n = Math.max(1, a.count());
                if (com.dshmc.server.Miner.get().isBusy()) return true;
                boolean ok = com.dshmc.server.Miner.get().start(p, ore, n);
                return ok ? true : fail("no-ore");
            }
            case "SHELTER": {
                boolean ok = com.dshmc.server.Shelter.get().start(p);
                return ok ? true : fail("shelter-start");
            }
            case "NIGHT_SHELTER": {
                // 夜间最小掩体（防幻翼）：有顶位置 → 挖土坡壁龛 → 4 格临时掩体。
                // 每轮只推进一步，NightShelter 自己不 tick。
                com.dshmc.server.NightShelter ns = com.dshmc.server.NightShelter.get();
                boolean ok = ns.start(p);
                if (!ok) {
                    // 平地+没材料：60s 内别再撞，让正常决策（回家/干活）先跑
                    nightShelterRetryAt = System.currentTimeMillis() + 60_000;
                    return fail("night-shelter-"
                            + (ns.lastError() == null ? "failed" : ns.lastError()));
                }
                return true;
            }
            case "FARM": {
                // 记忆里的田：走到附近，把 3×3 交回 Farmer（单轮：收完补种）
                BlockPos field = Memory.get().nearestField(p, 64);
                if (field == null) return fail("no-field");
                double dist = Math.hypot(p.getX() - field.getX(), p.getZ() - field.getZ());
                if (dist > 6) {
                    boolean went = ServerActions.walkTo(p, field.getX(), field.getY(),
                            field.getZ(), 192, 30);
                    return went ? true : fail("no-path");
                }
                boolean ok = com.dshmc.server.Farmer.get().startAt(p, field);
                return ok ? true : fail("farm-start");
            }
            case "EAT": {
                return eatSomething(p) ? true : fail("no-food");
            }
            case "CRAFT": {
                // 服务端权威合成（ServerCraft 会遍历所有能产出该物品的配方，
                // 因为同一个产物可能有多个配方 —— 比如木棍有竹子的版本）。
                String item = a.item();
                if (item == null) return fail("no-item");
                int n = Math.max(1, a.count());
                int before = countItem(p, item);
                // 🔴 走**带依赖链**的合成：只有 1 个原木时也能先做木板再做工作台。
                //    直接 craft() 会报「所有配方都缺材料」然后每 500ms 重试（实测）。
                int made = com.dshmc.bridge.ServerCraft.craftWithDeps(
                        level.getServer(), p, item, n);
                int after = countItem(p, item);
                // 🔴 成功判据看背包变化，不看返回值 —— craft 返回成功但背包没动
                //    意味着材料被吃了却没产出（这类 bug 只能靠前后对比抓）。
                Log.info("[CRAFT] " + item + " x" + n + " made=" + made
                        + " before=" + before + " after=" + after);
                if (after > before) {
                    JsonObject ev = new JsonObject();
                    ev.addProperty("item", item);
                    ev.addProperty("count", after - before);
                    Trace.event("craft", ev);
                }
                return after > before ? true : fail("craft-failed");
            }
            case "STORE": {
                BlockPos c = findStoreTarget(p);
                if (c == null) return fail("no-container");
                if (!com.dshmc.server.ServerInteract.canReach(p, c)) {
                    boolean went = ServerActions.walkTo(p, c.getX(), c.getY(), c.getZ(), 128, 20);
                    return went ? true : fail("no-path");
                }
                int moved = com.dshmc.server.ServerInteract.storeSurplus(p, c);
                if (moved > 0) Memory.get().noteContainer(c, "chest");
                return moved > 0 ? true : fail("nothing-to-store");
            }
            case "FOLLOW_CASUAL": {
                ServerPlayer other = com.dshmc.server.ServerInteract.nearestPlayer(p, 32);
                if (other == null) return fail("no-player");
                if (other.distanceToSqr(p) <= 25.0) {
                    return com.dshmc.server.ServerInteract.facePlayer(p, other) ? true : fail("look-failed");
                }
                BlockPos t = other.blockPosition();
                return ServerActions.walkTo(p, t.getX(), t.getY(), t.getZ(), 128, 30);
            }
            case "SIT_WITH": {
                ServerPlayer other = com.dshmc.server.ServerInteract.nearestPlayer(p, 32);
                if (other == null) return fail("no-player");
                ServerActions.stop(p);
                com.dshmc.server.ServerInteract.facePlayer(p, other);
                p.setShiftKeyDown(true);   // 蹲下=陪坐（没有"坐"这个动作，别演）
                return true;
            }
            case "SHOW_ITEM": {
                ServerPlayer other = com.dshmc.server.ServerInteract.nearestPlayer(p, 32);
                if (other == null) return fail("no-player");
                if (showItem == null) return fail("nothing-to-show");
                if (other.distanceToSqr(p) > 144.0) {
                    BlockPos t = other.blockPosition();
                    return ServerActions.walkTo(p, t.getX(), t.getY(), t.getZ(), 128, 30);
                }
                if (showPrevSlot < 0) showPrevSlot = p.getInventory().selected;
                boolean held = com.dshmc.server.ServerInteract.holdBlock(p, showItem);
                com.dshmc.server.ServerInteract.facePlayer(p, other);
                if (held) {
                    Memory.get().noteSharedEvent(other.getGameProfile().getName(),
                            "他看见我挖到 " + showItem);
                    Log.info("[SHOW] 给 " + other.getGameProfile().getName() + " 看 " + showItem);
                    showUntil = System.currentTimeMillis() + 2000;
                }
                return held ? true : fail("hold-failed");
            }
            case "LOOK_PLAYER": {
                ServerPlayer other = com.dshmc.server.ServerInteract.nearestPlayer(p, 32);
                if (other == null) return fail("no-player");
                return com.dshmc.server.ServerInteract.facePlayer(p, other) ? true : fail("look-failed");
            }
            case "APPROACH_PLAYER": {
                ServerPlayer other = com.dshmc.server.ServerInteract.nearestPlayer(p, 32);
                if (other == null) return fail("no-player");
                if (other.distanceToSqr(p) <= 9.0) {
                    return com.dshmc.server.ServerInteract.facePlayer(p, other) ? true : fail("look-failed");
                }
                BlockPos target = other.blockPosition();
                boolean went = ServerActions.walkTo(p, target.getX(), target.getY(),
                        target.getZ(), 128, 30);
                if (went) {
                    Memory.get().notePlayerSeen(other.getGameProfile().getName(),
                            other.getBlockX(), other.getBlockY(), other.getBlockZ());
                }
                return went ? true : fail("no-path");
            }
            case "SLEEP": {
                // 夜里：记忆/附近找床 → 走过去 → 躺下（原版负责拒绝白天/有怪/太远）
                if (p.isSleeping()) {
                    // 原版 sleepStatus 只统计"真玩家"时会不跳夜：5 秒后自己推进到早上
                    long nowMs = System.currentTimeMillis();
                    long tod = ((ServerLevel) p.level()).getDayTime() % 24000L;
                    if (sleepSince > 0 && nowMs - sleepSince > 5000
                            && tod > 12500L) {
                        ServerLevel lvl = (ServerLevel) p.level();
                        long advance = 24000L - tod + 10L;
                        lvl.setDayTime(lvl.getDayTime() + advance);
                        p.stopSleeping();
                        sleepSince = 0;
                        Log.info("[SLEEP] 原版没跳夜，手动推进 " + (advance / 20) + "s 到早晨");
                    }
                    return true;
                }
                BlockPos bed = Memory.get().nearestBed(p, 64);
                if (bed == null) bed = com.dshmc.server.ServerInteract.nearestBed(p, 24);
                if (bed == null) return fail("no-bed");
                if (!com.dshmc.server.ServerInteract.canReach(p, bed)) {
                    BlockPos stand = standSpotNextTo(level, bed);
                    if (stand == null) return fail("no-stand-spot");
                    boolean went = ServerActions.walkTo(p, stand.getX(), stand.getY(),
                            stand.getZ(), 128);
                    return went ? true : fail("no-path");
                }
                boolean slept = com.dshmc.server.ServerInteract.sleepInBed(p, bed);
                if (slept) {
                    sleepSince = System.currentTimeMillis();
                    Memory.get().noteBed(bed);
                }
                return slept ? true : fail("sleep-refused");
            }
            case "SMELT": {
                // 状态机：加料 → 等烧 → 取产物（塔在 FakePlayer.tick 里推进）
                int n = Math.max(1, a.count());
                boolean started = Smelt.get().start(p, a.item(), n);
                if (!started) {
                    // F1：熔炼失败（没燃料/没原料/没熔炉）→ 60 秒内不再选它，
                    //    让目标层去做别的事（找燃料/采集/探索），而不是每 500ms 空跑。
                    smeltBlockedUntil = System.currentTimeMillis() + 60_000;
                    return fail("smelt-unavailable");
                }
                return true;
            }
            case "PLACE": {
                if (a.item() == null) return fail("no-item");
                return com.dshmc.server.ServerInteract.placeFromInventory(p, a.item())
                        ? true : fail("place-failed");
            }
            case "STOP":
                ServerActions.stop(p);
                Pickup.get().reset();
                return true;
            case "JUMP":
            case "SURFACE":
                // 溺水反射：往上抬，直到头出水面
                return ServerActions.swimUp(p);
            case "MOVE_AWAY":
                // 脚下岩浆/火：往最近的安全落点走
                return ServerActions.escapeDanger(p, a.dist());
            case "FLEE": {
                // 🔴 旧版这里只有一行「还没接到」——濒死反射每 500ms 空转，
                //    人原地不动直到被打死（实测 MCS 上刷了 26 次）。
                Entity threat = nearest(p, level, Monster.class, 24);
                if (threat == null) return fail("no-threat");
                if (threat.distanceToSqr(p) > 100) return true; // 已经够远
                return ServerActions.fleeFrom(p, threat) ? true : fail("flee-failed");
            }
            case "FOLLOW_PLAYER":
                return com.dshmc.server.ServerInteract.followNearestPlayer(p, null)
                        ? true : fail("no-player");
            default:
                return fail("unimplemented");
        }
    }

    private static long nextFollowCheck = 0;

    /**
     * 用户口径（2026-12-02）：别自己盖房/围庇护所，跟着人走、顺手插火把就行。
     * 玩家在 24 格内、她没有危险时，优先跟着玩家（5 格内就看着/待着）。
     */
    private static Decide.Decision followIfNeeded(ServerPlayer p, long now) {
        if (now < nextFollowCheck) return null;
        nextFollowCheck = now + 1000;
        var other = com.dshmc.server.ServerInteract.nearestPlayer(p, 24);
        if (other == null) return null;
        if (p.getHealth() < 12) return null;
        var level = (net.minecraft.server.level.ServerLevel) p.level();
        if (nearest(p, level,
                net.minecraft.world.entity.monster.Monster.class, 12) != null) return null;
        double dist = p.position().distanceTo(other.position());
        // 玩家被怪打（hp<14）→ 先帮忙，再跟随
        var threat = nearest(p, (net.minecraft.server.level.ServerLevel) p.level(),
                net.minecraft.world.entity.monster.Monster.class, 16);
        double hostileDist = threat == null ? 99 : threat.distanceToSqr(other);
        if (com.dshmc.brain.Social.shouldAssist(p.getHealth(), other.getHealth(),
                dist, Math.sqrt(hostileDist))) {
            return new Decide.Decision("act", "social:assist", "companion", null,
                    Action.assist(), "帮他打怪", null, false, "social", null);
        }
        // 自主性门（2026-12-02 用户反馈）：以前玩家在 24 格内就无条件跟，
        // 覆盖了所有其他目标。现在只有“她闲着 + 玩家在动 + 距离>4”才跟；
        // 她正在做事/玩家站着不动 → 去干自己的事（WANDER/目标层）。
        boolean idle = currentGoal == null || "idle".equals(currentGoal)
                || "companion".equals(currentGoal) || "follow_player".equals(currentGoal);
        boolean playerMoving = other.getDeltaMovement().horizontalDistanceSqr() > 1.0E-4;
        if (!com.dshmc.brain.Social.shouldFollow(idle, playerMoving, dist)) return null;
        return new Decide.Decision("act", "social:follow-human", "companion", null,
                Action.followCasual(), "跟着人", null, false, "social", null);
    }

    /**
     * 陪伴第一课：注意到人。
     *
     * 只在她"闲着"时生效；有执念/正事时她会继续做自己的事（自主性 > 讨好）。
     * 久别（>5 分钟）或第一次见 → 走过去；否则离得近就看一眼。
     */
    private static Decide.Decision socialIfNeeded(ServerPlayer p, long now, Decide.Decision d) {
        if (now < nextSocialCheck) return null;
        nextSocialCheck = now + 1000;
        ServerPlayer other = com.dshmc.server.ServerInteract.nearestPlayer(p, 24);
        if (other == null) return null;
        double dist = p.position().distanceTo(other.position());
        if (dist > com.dshmc.brain.Social.NOTICE_DIST) return null;
        String name = other.getGameProfile().getName();
        // 玩家移动/静止判定（1s 一次）
        boolean samePlayer = lastOtherId != null && lastOtherId.equals(other.getUUID());
        boolean playerMoving = samePlayer
                && Math.hypot(other.getX() - lastOtherX, other.getZ() - lastOtherZ) > 0.4;
        if (playerMoving || !samePlayer) playerStillSince = now;
        double playerStillSec = (now - playerStillSince) / 1000.0;
        lastOtherId = other.getUUID();
        lastOtherX = other.getX();
        lastOtherZ = other.getZ();
        var last = Memory.get().lastPlayerSeen(name);
        long since = last == null ? -1 : (now - last.t()) / 1000;
        boolean idleGoal = d == null || "idle".equals(d.goal()) || "explore".equals(d.goal())
                || "shelter".equals(d.goal()) || "companion".equals(d.goal());
        boolean business = !idleGoal || !com.dshmc.brain.MotiveStore.get().obsessions().isEmpty();
        com.dshmc.brain.Social.Reaction r = com.dshmc.brain.Social.decide(
                dist, business, since, idleGoal);
        if (r == com.dshmc.brain.Social.Reaction.NONE) return null;
        boolean fresh = last == null || now - last.t() > 60_000;
        if (fresh) {
            Memory.get().notePlayerSeen(name, other.getBlockX(), other.getBlockY(), other.getBlockZ());
            Log.info("[SOCIAL] 看到 " + name + "（" + String.format("%.1f", dist) + " 格）");
        }
        // 陪伴第二课：跟随/陪坐/分享（都在"闲着"时才做）
        com.dshmc.brain.Social.Reaction together =
                com.dshmc.brain.Social.decideTogether(dist, business, idleGoal,
                        playerMoving, playerStillSec, showItem != null);
        if (together == com.dshmc.brain.Social.Reaction.SHOW) {
            return socialSay(p, name, new Decide.Decision("act", "social:show", "companion", null,
                    Action.showItem(), "给他看 " + showItem, null, false, "social", name));
        }
        if (together == com.dshmc.brain.Social.Reaction.SIT) {
            return socialSay(p, name, new Decide.Decision("act", "social:sit", "companion", null,
                    Action.sitWith(), "坐他旁边", null, false, "social", name));
        }
        if (together == com.dshmc.brain.Social.Reaction.FOLLOW) {
            return socialSay(p, name, new Decide.Decision("act", "social:follow", "companion", null,
                    Action.followCasual(), "跟着他", null, false, "social", name));
        }
        if (r == com.dshmc.brain.Social.Reaction.LOOK || dist <= com.dshmc.brain.Social.NEAR_DIST) {
            return socialSay(p, name, new Decide.Decision("act", "social:notice", "companion", null,
                    Action.lookPlayer(), "看到 " + name, null, false, "social", name));
        }
        return socialSay(p, name, new Decide.Decision("act", "social:reunion", "companion", null,
                Action.approachPlayer(), "好久不见 " + name, null, false, "social", name));
    }

    /** 陪伴决策返回前顺带"说一句"（异步、不阻塞；Say 内部有冷却/开关） */
    private static Decide.Decision socialSay(ServerPlayer p, String name, Decide.Decision d) {
        try {
            com.dshmc.bridge.Say.get().maybeSpeak(p, name,
                    com.dshmc.bridge.Say.contextOf(p, name, d));
        } catch (Throwable ignored) {
        }
        return d;
    }

    /** 这个"资源种类"是否需要镐才能掉落 */
    private static boolean needsPickaxe(String kind) {
        if (kind == null) return false;
        return kind.equals("stone") || kind.equals("cobblestone") || kind.endsWith("_ore")
                || kind.equals("deepslate") || kind.equals("coal_ore") || kind.equals("iron_ore");
    }

    /** 背包里最好的镐（木→石→铁→金→钻石） */
    private static String firstPickaxe(ServerPlayer p) {
        for (String id : new String[]{"diamond_pickaxe", "iron_pickaxe", "stone_pickaxe",
                "wooden_pickaxe", "golden_pickaxe"}) {
            if (com.dshmc.server.ServerInteract.countItemBare(p, id) > 0) return id;
        }
        return null;
    }

    /** 挖到的方块 -> 可以拿给玩家看的物品（只挑有意思的） */
    private static String showableOf(String blockKind) {
        if (blockKind == null) return null;
        return switch (blockKind) {
            case "iron_ore", "deepslate_iron_ore" -> "raw_iron";
            case "coal_ore", "deepslate_coal_ore" -> "coal";
            case "copper_ore", "deepslate_copper_ore" -> "raw_copper";
            case "gold_ore", "deepslate_gold_ore" -> "raw_gold";
            case "diamond_ore", "deepslate_diamond_ore" -> "diamond";
            case "redstone_ore", "deepslate_redstone_ore" -> "redstone";
            case "lapis_ore", "deepslate_lapis_ore" -> "lapis_lazuli";
            case "emerald_ore", "deepslate_emerald_ore" -> "emerald";
            default -> null;
        };
    }

    /**
     * 夜里睡觉（维护决策）：有床、没怪、天黑了就躺下；原版会跳过夜晚。
     */
    private static Decide.Decision sleepIfNeeded(ServerPlayer p, long now, Feature f) {
        if (p.isSleeping()) {
            return new Decide.Decision("act", "maintenance:sleep", "sleep", null,
                    Action.sleep(), "还在睡", null, false, "rule", null);
        }
        if (now < nextSleepCheck) return null;
        nextSleepCheck = now + 3000;
        return computeSleep(p, f);
    }

    /** 只读判据（自检/监控用）：现在会去睡吗（不看 3s 节流） */
    public static Decide.Decision computeSleep(ServerPlayer p, Feature f) {
        if (!isNightNow(p)) return null;
        if (f != null && f.hostileDist() < 10) return null;
        BlockPos bed = Memory.get().nearestBed(p, 64);
        if (bed == null) bed = com.dshmc.server.ServerInteract.nearestBed(p, 24);
        if (bed == null) return null;
        return new Decide.Decision("act", "maintenance:sleep", "sleep", null,
                Action.sleep(), "夜深了，去睡", null, false, "rule", null);
    }

    /* --------------------------------------------- 夜间最小掩体（防幻翼） --- */

    /**
     * 夜里没床时的维护决策：别露天站着（2026-12-02 审计 #2：Phantom 3 次）。
     *
     * 有顶 → 原地待着；见天 → 找现成有顶位置 / 挖土坡壁龛 / 4 格临时掩体。
     * 连续死亡（120s 内 ≥2 次）后夜间不许再回原开阔点。
     */
    private static Decide.Decision nightShelterIfNeeded(ServerPlayer p, long now, Feature f) {
        if (now < nightShelterRetryAt) return null;
        if (now < nextNightShelterCheck) return null;
        nextNightShelterCheck = now + 1000;
        return computeNightShelter(p, f);
    }

    /** 只读判据（自检/监控用）：夜里需要最小掩体吗（不看 1s 节流）。 */
    public static Decide.Decision computeNightShelter(ServerPlayer p, Feature f) {
        if (p == null || p.isSleeping()) return null;
        if (com.dshmc.server.Riding.get().isBusy()) return null;
        // 矿道/农场状态机自己在走自己的路（夜里矿道本身就是有顶安全区），别抢它的路
        if (com.dshmc.server.Miner.get().isBusy() || com.dshmc.server.Farmer.get().isBusy()) return null;
        if (!isNightNow(p)) return null;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos feet = p.blockPosition();
        boolean exposed = com.dshmc.server.NightShelter.exposed(level, feet);
        boolean covered = !exposed;
        BlockPos bed = Memory.get().nearestBed(p, 64);
        if (bed == null) bed = com.dshmc.server.ServerInteract.nearestBed(p, 24);
        boolean hasBed = bed != null;
        boolean loop = consecutiveDeaths(System.currentTimeMillis(), lastDeathAt, deathStreak);
        double hp = f == null ? p.getHealth() : f.hp();
        double food = f == null ? p.getFoodData().getFoodLevel() : f.food();
        double hostile = f == null ? 99 : f.hostileDist();
        NightSafety.Plan plan = NightSafety.plan(true, false, hasBed, covered, exposed, loop,
                hostile, hp, food);
        if (plan == NightSafety.Plan.SLEEP || plan == NightSafety.Plan.NONE) return null;
        if (plan == NightSafety.Plan.HOLD) {
            // 停掉旧路：否则上一轮的"回家"路径会把她从掩体里带出去
            if (ServerActions.isWalking()) ServerActions.stop(p);
            return new Decide.Decision("idle", "maintenance:night-shelter:hold", "shelter",
                    null, null, loop ? "连续死亡后，夜里待在掩体里不出去" : "夜里在掩体里待着",
                    null, false, "rule", null);
        }
        // SEARCH_COVER / DIG_IN / BUILD_COVER 的具体手段由 NightShelter 按现场条件选
        return new Decide.Decision("act", "maintenance:night-shelter", "shelter", null,
                Action.nightShelter(), loop ? "连续死亡后，优先找掩体" : "夜里找最小掩体",
                null, false, "rule", null);
    }

    /**
     * 背包快满时先存箱（A2）。
     *
     * 触发：可存件数 ≥32 或空槽 ≤2，且 8 格内有容器。做成"维护决策"而不是新目标，
     * 因为它是**任何长期目标开始前都该做的事**；trace 里会以 goal=store_items 出现。
     */
    private static Decide.Decision storeIfNeeded(ServerPlayer p, long now) {
        if (now < nextStoreCheck) return null;
        nextStoreCheck = now + 2000;
        try {
            int surplus = com.dshmc.server.ServerInteract.surplusCount(p);
            boolean full = com.dshmc.server.ServerInteract.emptySlots(p) <= 2;
            if (surplus < 32 && !full) return null;
            BlockPos c = findStoreTarget(p);
            if (c == null) return null;
            return new Decide.Decision("act", "maintenance:store", "store_items", null,
                    Action.store(), "背包快满了，先存箱", null, false, "rule", null);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 存箱目标：先扫 8 格，再查 K3 记忆里的容器（40 格内）——"回基地存箱"靠这个 */
    private static BlockPos findStoreTarget(ServerPlayer p) {
        BlockPos near = com.dshmc.server.ServerInteract.nearestContainer(p, 8);
        if (near != null) return near;
        return Memory.get().nearestContainer(p, 40);
    }

    /** 记下失败原因并返回 false（语料里 result.reason 要看得到"为什么没做成"） */
    private static boolean fail(String reason) {
        lastFailureReason = reason;
        return false;
    }

    /**
     * 结算上一轮动作：位移、背包变化、是否到达 —— 这些在动作执行的同一 tick 里看不到，
     * 要等到下一轮决策（约 500ms 后）才成立。
     */
    private static void flushPendingResult(ServerPlayer p) {
        if (pendingGoal == null) return;
        String goal = pendingGoal;
        pendingGoal = null;
        try {
            double moved = Math.hypot(p.getX() - pendingX, p.getZ() - pendingZ);
            boolean arrived = pendingTargetX != null && pendingTargetZ != null
                    && Math.hypot(p.getX() - pendingTargetX, p.getZ() - pendingTargetZ) <= 3.0;
            com.google.gson.JsonObject delta = new com.google.gson.JsonObject();
            com.google.gson.JsonArray pos = new com.google.gson.JsonArray();
            pos.add((int) Math.round(p.getX() - pendingX));
            pos.add(0);
            pos.add((int) Math.round(p.getZ() - pendingZ));
            delta.add("pos", pos);
            var invDelta = Trace.invDelta(pendingInv, Trace.invCounts(p));
            if (invDelta != null && invDelta.has("inv")) delta.add("inv", invDelta.get("inv"));
            Trace.result(goal, pendingType, pendingOk, pendingReason, pendingExecMs,
                    delta, moved, arrived);
        } catch (Throwable ignored) {
        }
        pendingInv = null;
        pendingTargetX = null;
        pendingTargetZ = null;
    }

    /**
     * 卡住时先走开一小段（10 格）。
     *
     * 🔴 不能用 exploreFor（24 格）：卡住的位置往往连 10 格都难走，24 格更搜不到，
     *    于是"自救"也失败、每轮继续 no-path。小目标成功率高，先离开当前位置再说。
     */
    private static boolean unstuckWalk(ServerPlayer p) {
        for (int i = 0; i < 4; i++) {
            double ang = RNG.nextDouble() * Math.PI * 2;
            int tx = (int) p.getX() + (int) (Math.cos(ang) * 10);
            int tz = (int) p.getZ() + (int) (Math.sin(ang) * 10);
            if (ServerActions.walkTo(p, tx, (int) p.getY(), tz, 96, 20)) return true;
        }
        return false;
    }

    /** 把附近实体全列出来（诊断"掉落物到底存不存在"） */
    private static void dumpNearbyEntities(ServerPlayer p, ServerLevel level, double r) {
        var list = level.getEntities(p, p.getBoundingBox().inflate(r));
        StringBuilder sb = new StringBuilder("[ENT] 附近 " + list.size() + " 个实体：");
        int n = 0;
        for (Entity e : list) {
            if (n++ >= 12) {
                sb.append(" …");
                break;
            }
            sb.append(" ").append(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath())
                    .append("@").append((int) e.getX()).append(",").append((int) e.getY())
                    .append(",").append((int) e.getZ())
                    .append("(").append(String.format("%.1f", Math.sqrt(e.distanceToSqr(p)))).append("m)");
            if (e instanceof net.minecraft.world.entity.item.ItemEntity ie) {
                sb.append("[").append(ie.getItem().getHoverName().getString()).append("]");
            }
        }
        Log.info(sb.toString());
    }

    /** 指令/自检用：吃背包里任意一样食物 */
    public static boolean eatNow(ServerPlayer p) {
        return eatSomething(p);
    }

    /** 吃背包里任意一样食物 */
    private static boolean eatSomething(ServerPlayer p) {
        // 已经在吃就别重新开始 —— 每次决策都调 useItem 会把进食进度重置，永远吃不完
        if (p.isUsingItem()) return true;
        var inv = p.getInventory();
        // 先吃熟食（烤肉/面包），再吃生的：人类会优先吃更好的
        for (int pass = 0; pass < 2; pass++) {
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty() || st.getFoodProperties(null) == null) continue;
            String foodId = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(st.getItem()).getPath();
            boolean cooked = foodId.startsWith("cooked_") || foodId.equals("baked_potato")
                    || foodId.equals("bread") || foodId.equals("golden_apple");
            if (pass == 0 && !cooked) continue;
            if (pass == 1 && cooked) continue;
            // 换到手上再吃
            p.getInventory().selected = i < 9 ? i : p.getInventory().selected;
            if (i >= 9) {
                // 主背包里的先换到快捷栏
                p.getInventory().setItem(p.getInventory().selected, st);
                inv.setItem(i, ItemStack.EMPTY);
            }
            boolean ok = ServerActions.use(p);
            Log.info("[EAT] 开始吃 " + net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(st.getItem()).getPath() + "（hp=" + p.getHealth()
                    + " food=" + p.getFoodData().getFoodLevel() + "）");
            return ok && p.getFoodData().getFoodLevel() > 0;
        }
        }
        // 没有现成食物：有小麦就做面包再吃（3 小麦 → 1 面包）
        if (com.dshmc.server.ServerInteract.countItemBare(p, "wheat") >= 3) {
            int made = com.dshmc.bridge.ServerCraft.craftWithDeps(
                    ((net.minecraft.server.level.ServerLevel) p.level()).getServer(), p, "bread", 1);
            if (made > 0) {
                Log.info("[EAT] 3 小麦做了面包，继续吃");
                return eatSomething(p);
            }
        }
        return false;
    }

    /** `<gameDir>/dshmc/explored.json` */
    private static java.nio.file.Path exploredPath() {
        return net.neoforged.fml.loading.FMLPaths.GAMEDIR.get()
                .resolve("dshmc").resolve("explored.json");
    }

    /* -------------------------------------------------------- 农场日常 --- */

    private static boolean farmLoopEnabled = true;
    private static long nextFarmCheck = 0;
    private static long lastFarmAt = 0;
    private static long lastExploreNote = 0;
    private static long lastExploreSave = 0;

    public static void setFarmLoop(boolean on) {
        farmLoopEnabled = on;
    }

    public static boolean isFarmLoop() {
        return farmLoopEnabled;
    }


    /** 夜里、有怪/血少、没床 → 把自己围起来躲着 */
    private static long nextSwordCheck = 0;

    /** 没剑就做一把石剑（有石头+木棍时）；战斗中拿剑打伤害更高 */
    private static Decide.Decision craftSwordIfNeeded(ServerPlayer p, long now) {
        if (now < nextSwordCheck) return null;
        nextSwordCheck = now + 60_000;
        for (String sword : new String[]{"iron_sword", "stone_sword", "wooden_sword"}) {
            if (com.dshmc.server.ServerInteract.countItemBare(p, sword) > 0) return null;
        }
        if (com.dshmc.server.ServerInteract.countItemBare(p, "cobblestone") < 2) return null;
        if (com.dshmc.server.ServerInteract.countItemBare(p, "stick") < 1) return null;
        return new Decide.Decision("act", "maintenance:craft-sword", "craft_sword", null,
                Action.craft("stone_sword", 1), "做把剑", null, false, "rule", null);
    }

    /** 回死亡点捡装备 */
    private static BlockPos recoverPoint = null;
    private static long recoverUntil = 0;
    public static void startRecover(int x, int y, int z) {
        recoverPoint = new BlockPos(x, y, z);
        recoverUntil = System.currentTimeMillis() + 120_000;
    }

    public static boolean isRecovering() {
        return recoverPoint != null;
    }

    public static void clearRecover() {
        recoverPoint = null;
        recoverUntil = 0;
    }

    /** 死亡点在附近、暂时没怪 → 回去捡装备。 */
    public static Decide.Decision recoverIfNeeded(ServerPlayer p, long now) {
        if (recoverPoint == null) return null;
        if (now > recoverUntil
                || p.blockPosition().distSqr(recoverPoint) <= 9) {
            clearRecover();
            return null;
        }
        var level = (net.minecraft.server.level.ServerLevel) p.level();
        boolean hostile = nearest(p, level,
                net.minecraft.world.entity.monster.Monster.class, 12) != null;
        if (hostile) return null;
        return new Decide.Decision("act", "maintenance:recover", "recover", null,
                Action.gotoPos(recoverPoint.getX(), recoverPoint.getZ(), "recover"),
                "回死亡点捡装备", null, false, "rule", null);
    }

    private static long nextEquipCheck = 0;
    private static long nextMoodCheck = 0;
    private static double lastHp = -1;
    private static long lastPlayerSeenAt = 0;
    private static long nextTorchAt = 0;

    /** 夜里玩家附近方块光 =0 → 在玩家旁边插一支火把（人类会随手点灯） */
    private static void torchNearPlayer(ServerPlayer p, long now) {
        if (!isNightNow(p)) return;
        if (com.dshmc.server.ServerInteract.countItemBare(p, "torch") < 1) return;
        var other = com.dshmc.server.ServerInteract.nearestPlayer(p, 16);
        if (other == null) return;
        var level = (net.minecraft.server.level.ServerLevel) p.level();
        BlockPos playerPos = other.blockPosition();
        if (level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, playerPos) > 0) return;
        int[][] offsets = {{2, 0}, {-2, 0}, {0, 2}, {0, -2}};
        for (int[] o : offsets) {
            BlockPos spot = playerPos.offset(o[0], 0, o[1]);
            for (int dy = -2; dy <= 2; dy++) {
                BlockPos feet = spot.above(dy);
                if (!"air".equals(com.dshmc.server.ServerActions.idAt(level, feet))) continue;
                if (!"air".equals(com.dshmc.server.ServerActions.idAt(level, feet.above())))
                    continue;
                if (!level.getBlockState(feet.below()).isSolid()) continue;
                if (com.dshmc.server.HomeLight.placeTorchAt(p, feet)) return;
                break;
            }
        }
    }

    /** 只读判据（自检用）：现在有生肉且附近有熔炉/燃料吗 */
    public static boolean canCookNow(ServerPlayer p) {
        if (p == null) return false;
        int raw = 0;
        for (String meat : new String[]{"beef", "porkchop", "mutton", "chicken", "rabbit"}) {
            raw += com.dshmc.server.ServerInteract.countItemBare(p, meat);
        }
        if (raw < 1) return false;
        return com.dshmc.server.ServerInteract.furnaceStatus(p).contains("熔炉");
    }

    private static long nextCookCheck = 0;
    private static long lastCookAt = 0;

    /** 背包里有生肉、附近有熔炉且有燃料 → 每天最多每 10 分钟烤一次 */
    private static Decide.Decision cookIfNeeded(ServerPlayer p, long now) {
        if (com.dshmc.brain.Smelt.get().isBusy()) return null;
        if (now < nextCookCheck) return null;
        nextCookCheck = now + 30_000;
        if (now - lastCookAt < 10 * 60_000) return null;
        if (p.getHealth() < 12) return null;
        int raw = 0;
        for (String meat : new String[]{"beef", "porkchop", "mutton", "chicken", "rabbit"}) {
            raw += com.dshmc.server.ServerInteract.countItemBare(p, meat);
        }
        if (raw < 1) return null;
        // 附近要有熔炉（Smelt.start 自己会再校验一次）
        if (!com.dshmc.server.ServerInteract.furnaceStatus(p).contains("熔炉")) return null;
        lastCookAt = now;
        return new Decide.Decision("act", "maintenance:cook", "cook", null,
                Action.cook(), "烤点肉", null, false, "rule", null);
    }

    private static long nextCampCheck = 0;
    private static long lastCampAt = 0;

    /**
     * 人类式基地：白天、家里附近没有箱子/熔炉/床/工作台/篝火时，摆一套露天的。
     * 不盖墙、不盖顶 —— 用户口径：真人不会自己盖要塞。
     */
    private static Decide.Decision campIfNeeded(ServerPlayer p, long now) {
        if (com.dshmc.server.BaseCamp.get().isBusy()) return null;
        if (now < nextCampCheck) return null;
        nextCampCheck = now + 5 * 60_000;
        if (isNightNow(p)) return null;
        if (p.getHealth() < 16 || p.getFoodData().getFoodLevel() < 14) return null;
        var anchor = com.dshmc.brain.MotiveStore.get().homeAnchor();
        if (anchor == null) return null;
        BlockPos home = new BlockPos(anchor.x(), anchor.y(), anchor.z());
        if (p.blockPosition().distSqr(home) > 16 * 16) return null;
        var level = (net.minecraft.server.level.ServerLevel) p.level();
        boolean established = com.dshmc.server.BaseCamp.stationsNear(level, home, 6);
        if (established && !com.dshmc.server.BaseCamp.repairNeeded(p)) return null;
        if (!com.dshmc.server.BaseCamp.canBuild(p)) return null;
        if (now - lastCampAt < 15 * 60_000) return null;
        lastCampAt = now;
        return new Decide.Decision("act", "maintenance:camp", "camp", null,
                Action.camp(), "摆一套露天基地", null, false, "rule", null);
    }

    private static long nextLightCheck = 0;
    private static long lastLightAt = 0;

    /** 夜里在家附近、天太黑、有火把 → 点灯（M1 生存） */
    private static Decide.Decision lightIfNeeded(ServerPlayer p, long now, Feature f) {
        if (com.dshmc.server.HomeLight.get().isBusy()) return null;
        if (now < nextLightCheck) return null;
        nextLightCheck = now + 60_000;
        if (!isNightNow(p)) return null;
        if (now - lastLightAt < 10 * 60_000) return null;
        BlockPos center = null;
        var other = com.dshmc.server.ServerInteract.nearestPlayer(p, 32);
        if (other != null) {
            center = other.blockPosition();
        } else {
            var anchor = com.dshmc.brain.MotiveStore.get().homeAnchor();
            if (anchor != null) center = new BlockPos(anchor.x(), anchor.y(), anchor.z());
        }
        if (center == null) return null;
        if (p.blockPosition().distSqr(center) > 32 * 32) return null;
        if (com.dshmc.server.ServerInteract.countItemBare(p, "torch") < 2) return null;
        var level = (net.minecraft.server.level.ServerLevel) p.level();
        // 1.21.1：敌对生物需要方块光照=0 才会生成；方块光 >=1 就安全。
        if (level.getMaxLocalRawBrightness(center) >= 7) return null;
        lastLightAt = now;
        return new Decide.Decision("act", "maintenance:light", "light", null,
                Action.lightHome(), "给家里点灯", null, false, "rule", null);
    }

    /** 直接用服务端 dayTime 判夜（Feature.isNight 在测试服 flat 世界里可能为 false）。 */
    private static boolean isNightNow(ServerPlayer p) {
        long tod = ((net.minecraft.server.level.ServerLevel) p.level()).getDayTime() % 24000L;
        return tod >= 13000 && tod < 23000;
    }

    /** 白天、状态好、记得田、有种子 → 每 10 分钟去巡一次 */
    private static Decide.Decision farmIfNeeded(ServerPlayer p, long now) {
        if (!farmLoopEnabled || com.dshmc.server.Farmer.get().isBusy()) return null;
        if (now < nextFarmCheck) return null;
        nextFarmCheck = now + 60_000;
        long tod = ((net.minecraft.server.level.ServerLevel) p.level()).getDayTime() % 24000L;
        // 日程：农场只在早上/白天做（夜里不做）
        Schedule.Phase phase = Schedule.phaseOf(tod);
        if (phase != Schedule.Phase.MORNING && phase != Schedule.Phase.DAY) return null;
        if (p.getHealth() < 14 || p.getFoodData().getFoodLevel() < 12) return null;
        if (com.dshmc.server.ServerInteract.countItemBare(p, "wheat_seeds") < 4) return null;
        BlockPos field = Memory.get().nearestField(p, 64);
        if (field == null) return null;
        if (now - lastFarmAt < 10 * 60_000) return null;
        lastFarmAt = now;
        return new Decide.Decision("act", "maintenance:farm", "farm", null,
                Action.farm(), "去看看田", null, false, "rule", null);
    }

    /**
     * 走不动时的自救：有方块就垫高；没方块就把头顶/前方挖开。
     * 公开给自检用（wander-unstick）。
     */
    public static boolean tryWanderUnstick(ServerPlayer p) {
        if (p == null) return false;
        if (ServerActions.isPillarActive()) return true;
        int blocks = 0;
        for (String id : new String[]{"cobblestone", "dirt", "oak_planks", "oak_log",
                "stone", "gravel", "sand"}) {
            blocks += com.dshmc.server.ServerInteract.countItemBare(p, id);
        }
        if (blocks > 0 && ServerActions.startPillar(p)) return true;
        var level = (net.minecraft.server.level.ServerLevel) p.level();
        BlockPos up = p.blockPosition().above(2);
        String upId = ServerActions.idAt(level, up);
        if (!"air".equals(upId) && ServerActions.dig(p, up)) return true;
        var dir = p.getDirection();
        BlockPos front = p.blockPosition().relative(dir);
        if (!"air".equals(ServerActions.idAt(level, front))
                && ServerActions.dig(p, front)) return true;
        return false;
    }

    /**
     * 连续选不出 WANDER 目标时的自救（2026-12-02）。
     * 返回 true 表示已经开始垫高/挖开/传送；WANDER 与自检共用。
     */
    public static boolean wanderNoTargetStep(ServerPlayer p) {
        if (p == null) return false;
        if (++wanderNoTarget < 2) return false;
        wanderNoTarget = 0;
        if (tryWanderUnstick(p)) return true;
        BlockPos safe = ServerActions.findSafeSpot(p, 40);
        if (safe == null) return false;
        p.teleportTo(safe.getX() + 0.5, safe.getY(), safe.getZ() + 0.5);
        p.setDeltaMovement(0, 0, 0);
        ServerActions.stop(p);
        Log.info("[WANDER] 自救仍出不去，换安全点 " + safe.toShortString());
        return true;
    }

    /** 连续死亡判定（纯函数；重生与自检共用）。 */
    /** 目标列最高可站立 y（只在 A* 前给目标高度用；找不到返回 fallback）。 */
    private static int groundYAt(net.minecraft.server.level.ServerPlayer p, int x, int z, int fallback) {
        if (!(p.level() instanceof net.minecraft.server.level.ServerLevel lv)) return fallback;
        int minY = lv.getMinBuildHeight() + 2;
        int top = Math.min(lv.getHeight(
                net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) + 2,
                lv.getMaxBuildHeight() - 2);
        for (int y = top; y >= Math.max(minY, top - 16); y--) {
            net.minecraft.core.BlockPos q = new net.minecraft.core.BlockPos(x, y, z);
            if (com.dshmc.server.NightShelter.standable(lv, q)) return y;
        }
        return fallback;
    }

    public static boolean consecutiveDeaths(long now, long lastDeath, int streak) {
        return streak >= 2 && now - lastDeath <= 120_000L;
    }

    /** 闲逛/探索的方向轮换，避免一直撞同一面墙 */
    private static int exploreDir = 0;

    /* -------------------------------------------------------- 动机层 --- */

    /**
     * 把世界读成动机层输入（纯计算，供决策与自检共用）。
     *
     * @return 没有动机时返回 null（决策层行为与以前完全一致）
     */
    public static Motive.Input buildMotiveInput(ServerPlayer p, Feature f) {
        try {
            if (!com.dshmc.config.UserConfig.get().brain.motives) return null;
            MotiveStore store = MotiveStore.get();
            store.load();
            List<Motive.Anchor> anchors = store.anchors();
            List<Motive.Code> codes = store.codes();
            List<Motive.Obsession> obs = store.obsessions();
            if (anchors.isEmpty() && codes.isEmpty() && obs.isEmpty()) return null;
            Motive.Anchor home = store.homeAnchor();
            double dist = home == null ? 999
                    : Math.sqrt(Math.pow(p.getX() - home.x(), 2) + Math.pow(p.getZ() - home.z(), 2));
            boolean threatened = home != null && anchorThreatened(p, home);
            return new Motive.Input(f.hp(), f.food(), dist, threatened, f.isNight(),
                    anchors, codes, obs, motiveInv(p, obs), p.getX(), p.getZ());
        } catch (Throwable t) {
            Log.warn("[MOTIVE] 读取失败（本轮忽略动机）：" + t);
            return null;
        }
    }

    /** 离 anchor 6 格内有没有敌对目标（决定"要不要去护着"） */
    private static boolean anchorThreatened(ServerPlayer p, Motive.Anchor home) {
        ServerLevel level = (ServerLevel) p.level();
        AABB box = new AABB(home.x() - 6, home.y() - 5, home.z() - 6,
                home.x() + 7, home.y() + 6, home.z() + 7);
        for (Entity e : level.getEntities((Entity) null, box)) {
            if (e instanceof Monster) return true;
        }
        return false;
    }

    /** 执念 metric 里用到的物品计数 */
    private static Map<String, Integer> motiveInv(ServerPlayer p, List<Motive.Obsession> obs) {
        Map<String, Integer> inv = new LinkedHashMap<>();
        for (Motive.Obsession o : obs) {
            String m = o.metric();
            if (m != null && m.startsWith("inventory:")) {
                String item = m.substring("inventory:".length());
                if (!inv.containsKey(item)) inv.put(item, Pickup.countItem(p, item));
            }
        }
        return inv;
    }

    /** 推进执念；完成时开会话日志 + trace 事件 */
    private static void updateObsessions(ServerPlayer p, Motive.Input motive) {
        if (motive == null || motive.obsessions().isEmpty()) return;
        try {
            List<Motive.Obsession> completed = MotiveStore.get()
                    .updateProgress(motive.inv(), p.getX(), p.getZ());
            for (Motive.Obsession o : completed) {
                Log.info("[MOTIVE] 执念完成：" + o.title()
                        + "（" + o.metric() + " ≥ " + o.target() + "）");
                JsonObject ev = new JsonObject();
                ev.addProperty("id", o.id());
                ev.addProperty("title", o.title());
                ev.addProperty("goal", o.goal());
                Trace.event("obsession_done", ev);
            }
        } catch (Throwable t) {
            Log.warn("[MOTIVE] 执念更新失败：" + t);
        }
    }

    /**
     * 附近找不到资源时**走出去找**。
     *
     * 🔴 旧版 `findBlock` 半径只有 8×±4，找不到就 `return false` —— 在资源贫瘠的
     *    出生点（如 MCS 海边）会每 500ms 失败一次，目标被屏蔽后就只剩原地 WANDER，
     *    永远拿不到木头/石头。真玩家会往远处走一段。
     *
     * 走 24 格，四个方向轮着试；正在走就直接返回（别打断）。
     *
     * @return 是否成功开始走
     */
    public static boolean exploreFor(ServerPlayer p) {
        if (ServerActions.isWalking()) return true;
        BlockPos base = p.blockPosition();
        int[][] dirs = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};
        for (int i = 0; i < 4; i++) {
            int[] d = dirs[exploreDir % 4];
            exploreDir = (exploreDir + 1) % 4;
            int tx = base.getX() + d[0] * 24;
            int tz = base.getZ() + d[1] * 24;
            if (ServerActions.walkTo(p, tx, base.getY(), tz, 80, 30)) {  // 24 格探索：给 30ms 预算
                Log.info("[EXPLORE] 附近没有资源，往 " + tx + "," + tz + " 走");
                return true;
            }
        }
        Log.info("[EXPLORE] 四个方向都走不通");
        return false;
    }

    /** 按 kind 找最近的方块（log / stone / 任意方块名） */
    private static BlockPos findBlock(ServerPlayer p, ServerLevel level, String kind, int radius) {
        // 🔴 缓存：原来每次决策（500ms）都扫 25³ = 15625 个方块，
        //    而单人世界的服务端和玩家的客户端**同一个线程** ——
        //    等于每秒 3 万次 getBlockState 压在渲染线程上，玩家会明显卡。
        //    现在同一个目标最多找一次，3 秒内复用；目标被挖掉/变远了才重找。
        long now = System.currentTimeMillis();
        if (cachedKind != null && cachedKind.equals(kind) && cachedTarget != null
                && now - cachedAt < 3000
                && !ServerActions.idAt(level, cachedTarget).equals("air")) {
            return cachedTarget;
        }
        // 搜索盒从 25³ 降到 17×9×17 = 2601（原半径 12 全方向 → 8 水平 ±4 垂直）
        int hr = Math.min(radius, 8);
        int vr = 4;
        BlockPos base = p.blockPosition();
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -hr; dx <= hr; dx++) {
            for (int dy = -vr; dy <= vr; dy++) {
                for (int dz = -hr; dz <= hr; dz++) {
                    BlockPos q = base.offset(dx, dy, dz);
                    String id = ServerActions.idAt(level, q);
                    if (!matches(kind, id)) continue;
                    if (!isExposed(level, q)) continue;
                    double d = q.distToCenterSqr(p.position());
                    if (d < bestD) {
                        bestD = d;
                        best = q;
                    }
                }
            }
        }
        cachedKind = kind;
        cachedTarget = best;
        cachedAt = now;
        return best;
    }

    private static String cachedKind = null;
    private static BlockPos cachedTarget = null;
    private static long cachedAt = 0;

    /** 方块有没有露在外面：上下左右前后任一格是空气就算 */
    private static boolean isExposed(ServerLevel level, BlockPos q) {
        return ServerActions.idAt(level, q.above()).equals("air")
                || ServerActions.idAt(level, q.below()).equals("air")
                || ServerActions.idAt(level, q.north()).equals("air")
                || ServerActions.idAt(level, q.south()).equals("air")
                || ServerActions.idAt(level, q.east()).equals("air")
                || ServerActions.idAt(level, q.west()).equals("air");
    }

    /**
     * 找方块**旁边**的站立点（脚 + 头是空气，脚下是实心）。
     *
     * 为什么需要：AStar.findFeet 只看同一列，树干那列只会给出树顶。
     * 要挖树，得站到树旁边去。
     */
    private static BlockPos standSpotNextTo(ServerLevel level, BlockPos block) {
        net.minecraft.core.Direction[] dirs = {
                net.minecraft.core.Direction.NORTH, net.minecraft.core.Direction.SOUTH,
                net.minecraft.core.Direction.EAST, net.minecraft.core.Direction.WEST};
        for (net.minecraft.core.Direction d : dirs) {
            for (int dy = 0; dy >= -1; dy--) {
                BlockPos s = block.relative(d).above(dy);
                boolean feetAir = ServerActions.idAt(level, s).equals("air");
                boolean headAir = ServerActions.idAt(level, s.above()).equals("air");
                boolean floorSolid = !ServerActions.idAt(level, s.below()).equals("air");
                if (feetAir && headAir && floorSolid) return s;
            }
        }
        return null;
    }

    /** 数背包里某个物品有几个（裸名） */
    private static int countItem(ServerPlayer p, String bareName) {
        var inv = p.getInventory();
        int n = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
            if (id.equals(bareName)) n += st.getCount();
        }
        return n;
    }

    private static boolean matches(String kind, String id) {
        return switch (kind) {
            case "log" -> Vocab.isLog(id);
            case "stone" -> Vocab.isStone(id);
            default -> id.equals(kind);
        };
    }

    private static int countOf(ServerPlayer p, String kind) {
        var inv = p.getInventory();
        int n = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
            if (matches(kind, id) || (kind.equals("log") && id.endsWith("_log"))) n += st.getCount();
        }
        return n;
    }

    private static <T extends Entity> Entity nearest(ServerPlayer p, ServerLevel level, Class<T> type, double r) {
        AABB box = p.getBoundingBox().inflate(r);
        Entity best = null;
        double bestD = Double.MAX_VALUE;
        for (Entity e : level.getEntities(p, box)) {
            if (!type.isInstance(e)) continue;
            double d = e.distanceToSqr(p);
            if (d < bestD) {
                bestD = d;
                best = e;
            }
        }
        return best;
    }
}
