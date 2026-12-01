package com.dshmc.server;

import com.dshmc.bridge.AStar;
import com.dshmc.bridge.Log;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * 假玩家的动作层（服务端）。
 *
 * 和客户端的 {@code CommandExecutor} 是同一件事的两套实现：
 *   · 客户端版驱动"有客户端的玩家"，走 `mc.gameMode` / 输入包
 *   · 服务端版驱动假玩家，直接读 {@link ServerLevel}、直接调服务端 API
 *
 * 🔴 最容易踩的坑：**服务端玩家不会自己动。**
 *    有客户端的玩家由 `ServerGamePacketListenerImpl.handleMovePlayer` 按输入包挪；
 *    假玩家没有输入包 → `aiStep` 里 `isControlledByLocalInstance()` 为 false
 *    → `travel()` 根本不会被调用 → 站在那儿一动不动。
 *    所以这里用 {@link Entity#move(MoverType, Vec3)} 逐 tick 手动推位置，
 *    碰撞、液体、台阶都由原版 `move` 处理，我们只负责方向和跳跃。
 *
 * 每 tick 由 {@link FakePlayer#tick()} 调用。
 */
public final class ServerActions {

    /** 每 tick 走多远（格）。0.22 ≈ 4.4 格/秒，接近玩家步行速度（4.317） */
    private static final double STEP = 0.22;
    /** 跑步时的步幅（约 1.45 倍；真人冲刺约 1.3~1.5 倍速） */
    private static final double SPRINT_STEP = STEP * 1.45;
    /** 到路点多近算"到了" */
    private static final double NODE_REACH = 0.75;
    /** 走到这里就放弃（毫秒），防止永远卡在一条走不通的路上 */
    private static final long PATH_TIMEOUT_MS = 30000;

    /* ------------------------------ 寻路状态 ------------------------------ */

    private static List<BlockPos> path = null;
    /** 当前正在走去的目标格子 —— 用来避免每轮决策都重规划 */
    private static BlockPos walkGoal = null;
    /** 上次拒绝过的目标 —— 避免同一个不可达目标每轮刷日志 */
    private static BlockPos lastRejectedGoal = null;
    /**
     * 刚失败过的目标 + 时间。
     *
     * 🔴 为什么需要：一次失败的 A* 是最贵的搜索（要跑满节点上限），而决策机
     * 每 tickMs(500ms) 就会再问一次同一个目标。没有退避的话，一次走不通的
     * 目标会以每秒两次的频率重复烧掉服务端 tick —— 实测把单人世界的服务端
     * 拖到 41 tick 落后，玩家的按键因此要按住一两秒才响应。
     */
    private static BlockPos failedGoal = null;
    private static long failedGoalAt = 0;
    /** 同一个目标失败后 3 秒内不再花时间重算 */
    private static final long FAIL_BACKOFF_MS = 3000;
    /** 连续几次推不动，用来判断该不该抬腿 */
    private static int stepStallTicks = 0;
    /** 路径跟随诊断计数 */
    private static long followTicks = 0;
    /** 水平连续推不动的次数（通用脱困用） */
    private static int stuckH = 0;
    private static int nodeIdx = 0;
    private static long pathStartedAt = 0;
    private static long lastProgressAt = 0;
    private static Vec3 lastPos = Vec3.ZERO;
    /** 卡住检测：连续多久没动就放弃 */
    private static final long STUCK_MS = 2500;

    /* ---- 垫方块：跳起来把脚下那格填上，一格一格往上 ---- */
    private static boolean pillarActive = false;
    private static int pillarPhase = 0;      // 0=起跳 1=空中放块 2=等落地
    private static int pillarSteps = 0;
    private static BlockPos pillarBase = null;
    private static long pillarStartedAt = 0;
    private static long nextAutoPillarAt = 0;
    private static final int PILLAR_MAX_STEPS = 4;
    private static final long PILLAR_TIMEOUT_MS = 6000;

    private ServerActions() {}

    /* ------------------------------ 每 tick ------------------------------ */

    public static void tick(ServerPlayer p) {
        if (p == null) return;
        // 垫高是逐 tick 状态机：跳→空中放块→落地，优先于一切行走
        if (pillarActive) {
            tickPillar(p);
            return;
        }
        // 精走优先：它是"最后 1~2 格"，走完才回到路点跟随
        if (approachTarget != null) {
            tickApproach(p);
            return;
        }
        if (path == null) {
            maybeAutoPillar(p);  // 站着不动又被困住 → 试着自己垫出去
            tickLook(p, null);   // 站着也会慢慢看四周，而不是定格
            return;
        }

        long now = System.currentTimeMillis();
        if (now - pathStartedAt > PATH_TIMEOUT_MS) {
            Log.info("寻路超时，放弃（" + path.size() + " 个路点）");
            stop(p);
            return;
        }
        // 卡住检测：位置几乎没变就当走不通
        if (p.position().distanceToSqr(lastPos) > 0.0004) {
            lastPos = p.position();
            lastProgressAt = now;
        } else if (now - lastProgressAt > STUCK_MS) {
            // 卡住时先看探针：正面 ≥5 条射线被反射且墙高 ≥2 → 可能是"绕不过去的墙"，垫上去
            com.dshmc.server.WallProbe.Result wall = com.dshmc.server.WallProbe.get().result();
            if (wall.wallAhead() && wall.wallHeight() >= 2) {
                Log.info("[WALL] 前方墙 正面=" + wall.frontHits() + "/16 高="
                        + wall.wallHeight() + "，尝试垫上去");
                if (startPillar(p)) return;
            }
            Log.info("走路卡住了，放弃");
            stop(p);
            return;
        }

        if (nodeIdx >= path.size()) {
            Log.info("到达目标");
            stop(p);
            return;
        }

        BlockPos node = path.get(nodeIdx);
        // 下一步头/脚是关着的门/栅栏门：先右键打开（A* 已把门当可穿过）
        if (openDoorOnPath(p, node)) return;
        // 下一步脚下是岩浆：先铺一块不可燃方块（搭桥），这轮不走
        if (bridgeIfNeeded(p, node)) return;
        double tx = node.getX() + 0.5;
        double ty = node.getY();
        double tz = node.getZ() + 0.5;
        double dx = tx - p.getX();
        double dz = tz - p.getZ();
        double flat = Math.sqrt(dx * dx + dz * dz);

        // 到点判定：垂直容差原来只有 1.2 —— 而路点经常比人低 2 格（下坡）。
        // 实测：节点在 y=66，她在 y=68，水平只差 0.2，却因为 |2| > 1.2 永远不前进，
        // 每个 tick 原地推 0.22 格，卡在原地一整分钟。放宽到 2.5。
        boolean arrived = flat < NODE_REACH && Math.abs(ty - p.getY()) < 2.5;
        // 🔴 下台阶节点：水平到了但人还站在上一格，不能算到达（stair 矿道实测会原地停）。
        if (arrived && node.getY() < p.getY() - 0.6) arrived = false;
        if (arrived) {
            nodeIdx++;
            return;
        }

        // 朝目标方向推进（视线交给自由视线模型，不再焊死在行进方向）
        double unit = Math.max(1e-6, flat);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        tickLook(p, yaw);

        // 需要往上走一格 -> 起跳（Player 的 0.6 step height 上不去 1 格）
        boolean needUp = node.getY() > p.blockPosition().getY();
        if (needUp && p.onGround()) {
            p.jumpFromGround();
        }
        // 跑：路还长、地面平、血/饱食够才跑（真人也不会一直冲刺）
        int remaining = path.size() - nodeIdx;
        boolean sprint = com.dshmc.brain.Look.shouldSprint(
                path.size() - nodeIdx, needUp, p.getHealth(),
                p.getFoodData().getFoodLevel(),
                com.dshmc.config.UserConfig.get().behavior.sprint);
        dbgRemaining = remaining;
        dbgNeedUp = needUp;
        dbgFood = p.getFoodData().getFoodLevel();
        dbgSprint = sprint;
        p.setSprinting(sprint);
        lastSprinting = sprint;
        if (sprint) sawSprint = true;
        double stepLen = sprint ? SPRINT_STEP : STEP;
        double mx = (dx / unit) * stepLen;
        double mz = (dz / unit) * stepLen;

        Vec3 before = p.position();
        // 🔴 必须给垂直分量，否则她会**悬空**。
        //    我们只推水平、又没让原版重力接管（服务端玩家不会自己 travel），
        //    结果就是"浮在节点正上方 2 格、每 tick 原地推 0.22 格、永远到不了"。
        //    实测日志：[FOLLOW] at=21,66,84 me=21,68,84 flat=0.20 onGround=false
        double my = 0;
        if (!p.onGround() || node.getY() < p.getY() - 0.5) {
            my = -0.4; // 下落（往下走到节点高度）
        }
        // 🔴 上一格用**速度**，不是瞬移。
        //    服务端玩家不会自己 travel，所以原版 jumpFromGround() 只是设了个速度、
        //    没人结算；以前只好一 tick `move(0,1,0)` 抬一整格 —— 看着像瞬移。
        //    现在 0.3 格/tick：2~4 tick 上一格，肉眼就是「跳了一下」。
        if (needUp) my = 0.30;
        p.move(MoverType.SELF, new Vec3(mx, my, mz));
        double movedH = Math.hypot(p.getX() - before.x, p.getZ() - before.z);
        double movedY = p.getY() - before.y;

        if (needUp && movedY < 0.05) {
            // 抬不动 = 头上有天花板。攒 10 tick（正常上一格只要 2~4 tick）才动手，
            // 免得正常跳跃被误判成卡死。
            stepStallTicks++;
            if (stepStallTicks >= 10) {
                stepStallTicks = 0;
                // 节点能站就直接挪过去（等价于"再跳一次"），不能站就放弃这条路
                // 让上层重规划 —— 实测卡在「节点高 2 格」上整整 12 秒、什么错都不报。
                ServerLevel level = (ServerLevel) p.level();
                if (canStandAt(level, node)) {
                    p.teleportTo(node.getX() + 0.5, node.getY(), node.getZ() + 0.5);
                    p.setDeltaMovement(0, 0, 0);
                    Log.info("[STEP] 抬不上去（天花板），直接挪到节点 " + node.toShortString());
                } else {
                    Log.info("节点站不住（高 " + (node.getY() - p.blockPosition().getY())
                            + " 格），放弃这条路：" + node.toShortString());
                    stop(p);
                    return;
                }
            }
        } else if (movedH < STEP * 0.35) {
            // 🔴 通用脱困：**水平完全推不动**（被墙/树叶/方块夹住）。
            //    实测：节点在同高度只差 0.8 格，move() 位移是 0.000，
            //    onGround=false，她就永远杵在那儿；卡住检测要 2.5 秒才生效，
            //    而且生效后只会重规划同一条路。
            //    真人会自己蹭出去；她不会 —— 所以直接小步挪到节点上。
            //    位移只有 1 格左右，肉眼看不出来，但能立刻解除卡死。
            stepStallTicks = 0;
            stuckH++;
            // 12 tick（0.6 秒）推不动才算卡死。原来 3 tick 太激进 ——
            // 实测一秒内连发 16 次瞬移，她根本没来得及走。
            if (stuckH >= 12) {
                stuckH = 0;
                // 🔴 原来这里是「原地抬 0.1 格 + nodeIdx++」，两个问题：
                //    ① 原地抬升解除不了水平方向的阻挡（卡在墙角/树叶里时没用）；
                //    ② nodeIdx++ 直接跳过节点，等于**假装到了**，下一格再重复。
                //    改成：节点能站就直接挪过去（一小步、肉眼像个跳动），
                //    不能站就放弃这条路让上层从当前位置重规划。
                ServerLevel lvl = (ServerLevel) p.level();
                if (canStandAt(lvl, node)) {
                    p.teleportTo(node.getX() + 0.5, node.getY(), node.getZ() + 0.5);
                    p.setDeltaMovement(0, 0, 0);
                    nodeIdx++;
                    Log.info("[UNSTICK] 水平卡死，直接挪到节点 " + node.toShortString());
                } else {
                    Log.info("[UNSTICK] 水平卡死且节点站不住，放弃这条路：" + node.toShortString());
                    stop(p);
                    return;
                }
            }
        } else {
            stepStallTicks = 0;
            stuckH = 0;
        }

        // 🔴 路径跟随诊断：以前只能靠"没有卡住日志"反推她走没走，完全不够。
        //    每 20 tick（约 1 秒）把 节点索引 / 当前节点 / 本 tick 水平位移 打出来，
        //    一眼就能分辨"慢慢挪"和"完全不动"。
        followTicks++;
        if (followTicks % 60 == 0) {
            Log.info("[FOLLOW] node=" + nodeIdx + "/" + path.size()
                    + " at=" + node.toShortString()
                    + " me=" + (int) p.getX() + "," + (int) p.getY() + "," + (int) p.getZ()
                    + " flat=" + String.format("%.2f", flat)
                    + " moved=" + String.format("%.3f", movedH)
                    + " onGround=" + p.onGround());
        }
    }

    /* ------------------------------ 走路 ------------------------------ */

    /**
     * 用 A* 规划一条路并开始走。
     * @return 规划成功与否（走完要等 tick 推进）
     */
    public static boolean walkTo(ServerPlayer p, int x, int y, int z, int maxNodes) {
        return walkTo(p, x, y, z, maxNodes, AStar.DEFAULT_BUDGET_MS);
    }

    /**
     * 带 A* 预算的 walkTo（远处目标给更大预算，见 AStar.findAirPath 的注释）。
     */
    public static boolean walkTo(ServerPlayer p, int x, int y, int z, int maxNodes, long budgetMs) {
        ServerLevel level = (ServerLevel) p.level();
        // 坠落伤害预算：最多损失 hp-8 的血（fall-safe A*，见 FallProbe）
        com.dshmc.bridge.AStar.fallDamageBudget = Math.max(0, (int) p.getHealth() - 8);
        AStar.Voxels vox = voxels(level);
        BlockPos from = p.blockPosition();
        // 目标可能在空中/墙里，先找最近的可站立点
        BlockPos goal = AStar.findFeet(vox, x, z, y);
        if (goal == null) goal = new BlockPos(x, y, z);
        // 🔴 起点等于终点时 A* 返回空路径，以前被当成"找不到路"报错。
        //    实际含义是"已经到了"—— 必须算成功，否则调用方会以为走不过去。
        // 🔴 已经在走同一条路就别重规划。
        //    以前每 500ms 决策一次就调一次 walkTo，每次都把 path 换掉、nodeIdx 归零 ——
        //    结果她永远停在原地，日志刷满「开始走：11 个路点」却一步没动（实测）。
        if (isWalking() && goal.equals(walkGoal)) return true;
        if (goal.equals(from)
                || (p.position().distanceTo(Vec3.atCenterOf(goal)) < NODE_REACH
                    && Math.abs(goal.getY() - p.getY()) < 0.6)) {
            Log.info("已经在目标位置 " + goal + "，不用走");
            return true;
        }
        // 🔴 刚失败过的目标：3 秒内直接拒绝，不再花时间跑 A*。
        //    失败的搜索最贵（要跑满节点上限），而决策机每 500ms 会再来问一次。
        if (failedGoal != null && failedGoal.equals(goal)
                && System.currentTimeMillis() - failedGoalAt < FAIL_BACKOFF_MS) {
            return false;
        }
        // 真正要规划了才打这行：以前它在去重之前，决策机每 500ms 调一次就刷一条
        Log.info("[WALK] from=" + from + " feet=" + goal + " dy=" + (int) (goal.getY() - p.getY()));
        // 🔴 垂直落差守卫。
        //    最初设 4 是因为 findFeet 会把落脚点抬到树顶（dy=10，物理上爬不上去）。
        //    现在树顶问题已经在调用方修掉（走方块旁边的站立点），而 1 格台阶有
        //    step-up 顶着，所以这里放宽到 12：只拦明显荒谬的目标，不拦正常上坡。
        //    （实测：守卫 4 时她卡在 dy=5 的坡下，一步都不走。）
        double dy = goal.getY() - p.getY();
        if (Math.abs(dy) > 12) {
            // 同一个目标只抱怨一次：决策机每 500ms 会重试，以前每轮刷一条，
            // 3 秒就刷满 20 行（实测）。退避机制会把目标屏蔽掉，不需要日志陪着刷。
            if (!goal.equals(lastRejectedGoal)) {
                lastRejectedGoal = goal;
                Log.info("目标垂直落差 " + (int) dy + " 格太大，走不过去：" + goal);
            }
            return false;
        }
        // 有不可燃方块才允许"搭桥过岩浆"（A* 会给岩浆节点高代价，能绕就绕）
        boolean bridge = com.dshmc.server.ServerInteract.nonFlammableCount(p) > 0;
        List<BlockPos> found = AStar.findAirPath(vox, from, goal, maxNodes, budgetMs, bridge);
        AStar.Stats st = AStar.lastStats();
        // 慢搜索必须可见：服务端 tick 被谁吃掉，只能靠这条日志查。
        if (st.timedOut || st.ms >= 8) {
            Log.info("[A*] " + st.ms + "ms nodes=" + st.expanded
                    + (st.timedOut ? " 超预算放弃" : "") + " " + from.toShortString() + "->" + goal.toShortString());
        }
        if (found == null || found.isEmpty()) {
            Log.info("A* 找不到路：" + from + " -> " + goal + "（" + st.ms + "ms"
                    + (st.timedOut ? "，超预算" : "") + "）");
            failedGoal = goal;
            failedGoalAt = System.currentTimeMillis();
            return false;
        }
        path = found;
        walkGoal = goal;
        lastRejectedGoal = null;
        failedGoal = null;
        nodeIdx = 0;
        pathStartedAt = System.currentTimeMillis();
        lastProgressAt = pathStartedAt;
        lastPos = p.position();
        Log.info("开始走：" + found.size() + " 个路点 -> " + goal);
        return true;
    }

    /** 停下手上的走路 */
    public static void stop(ServerPlayer p) {
        walkGoal = null;
        followTicks = 0;
        stuckH = 0;
        path = null;
        nodeIdx = 0;
        stopApproach();
        if (p != null) {
            p.zza = 0f;
            p.xxa = 0f;
            p.setSprinting(false);
            lastDoor = null;
            lastDoorAt = 0;
        }
    }

    public static boolean isWalking() {
        return path != null;
    }

    /** 剩余路点数（调试用） */
    public static int remaining() {
        return path == null ? 0 : Math.max(0, path.size() - nodeIdx);
    }

    /* ------------------------------ 精细靠近 ------------------------------ */
    /**
     * 精走目标（掉落物这类小目标）。
     *
     * 🔴 为什么 A* 不够：A* 的路点是**方块中心**、到点判定 `NODE_REACH=0.75`，
     *    所以它只能把人带到"这一格附近"。而原版拾取盒是
     *    `AABB inflate(1.0, 0.5, 1.0)`（约 1.42 格）—— 差这半格就永远捡不起来。
     *    实测：她停在离物品 2.0 格处，`[PICKUP]` 空等 8 秒超时。
     */
    private static Vec3 approachTarget = null;

    /* ---------------------------------------------------------- 门/方块交互 --- */
    /** 刚开过的门（防同一 tick 反复开关） */
    private static BlockPos lastDoor = null;
    private static long lastDoorAt = 0;

    /* ------------------------------------------------------------ 视线 --- */

    /** 动作要求"看向某处"的锁定期（挖掘/攻击/放置时别被自由视线抢走） */
    private static long lookHoldUntil = 0;
    private static float lookYaw = 0;
    private static float lookPitch = 10;
    private static long lookNextRetargetAt = 0;
    private static float lookPhase = 0;
    /** 视线的"基准朝向"：走路时=行进方向；站着时=开始站定那一刻的朝向（固定，不随自身累计） */
    private static float lookBaseYaw = 0;
    private static long lookIdleSince = 0;
    /** 自由视线统计（selftest 用） */
    public static float lookPitchMin = 999, lookPitchMax = -999;
    public static boolean lastSprinting = false;
    /** 这条路上是否**曾经**冲刺过（走完就复位，selftest 用） */
    public static boolean sawSprint = false;

    /** 重置"这条路上跑过没"（selftest 场景开始时调用；walkTo 不再重置 —— 脑每 500ms
     *  重新 walkTo 会把标记清掉，导致 selftest 永远看不到冲刺） */
    public static void resetSprintStats() {
        sawSprint = false;
        lastSprinting = false;
        dbgRemaining = 0;
        dbgNeedUp = false;
        dbgSprint = false;
    }
    /* 冲刺判定诊断（selftest 报告用） */
    public static int dbgRemaining = 0, dbgFood = 0;
    public static boolean dbgNeedUp = false, dbgSprint = false;

    public static float lastPitch() {
        return lookPitch;
    }

    public static void resetLookStats() {
        lookPitchMin = 999;
        lookPitchMax = -999;
    }

    public static float lookPitchRange() {
        return lookPitchMax < lookPitchMin ? 0 : lookPitchMax - lookPitchMin;
    }

    /** 让某个动作在一段时间内"看向某处"（挖掘/攻击） */
    public static void holdLook(ServerPlayer p, float yaw, float pitch, long ms) {
        lookHoldUntil = System.currentTimeMillis() + ms;
        lookYaw = com.dshmc.brain.Look.wrap(yaw);
        lookPitch = Math.max(-80, Math.min(80, pitch));
        p.setYRot(lookYaw);
        p.setYHeadRot(lookYaw);
        p.setXRot(lookPitch);
    }

    /**
     * 自由视线：走路/待机时缓慢扫视，而不是把视线焊在行进方向上。
     *
     * @param movingYaw 行进方向（null = 站着）
     */
    private static void tickLook(ServerPlayer p, Float movingYaw) {
        long now = System.currentTimeMillis();
        if (now < lookHoldUntil) {
            applyLook(p);
            return;
        }
        if (lookNextRetargetAt == 0) {
            lookPhase = (float) (Math.random() * 6.28);
            lookYaw = p.getYRot();
            lookPitch = 10;
        }
        // 走路：基准 = 行进方向（每 tick 更新，方向本身连续）
        // 站着：基准 = 站定那一刻的朝向，**不能每 tick 拿当前朝向当基准**，
        //       否则目标 = 当前 + 偏移，偏移会一轮轮累加 → 人一直在转圈（实测）。
        if (movingYaw != null) {
            lookBaseYaw = movingYaw;
            lookIdleSince = 0;
        } else if (lookIdleSince == 0) {
            lookIdleSince = now;
            lookBaseYaw = p.getYRot();
        }
        if (now >= lookNextRetargetAt) {
            lookNextRetargetAt = now + 1500 + (long) (Math.random() * 3500);
            // 偶尔抬头看树/低头看地，其余时间看前方
            double r = Math.random();
            if (r < 0.15) lookPitch = -18 - (float) (Math.random() * 12);   // 抬头
            else if (r < 0.35) lookPitch = 28 + (float) (Math.random() * 18); // 低头看地
            else lookPitch = 6 + (float) (Math.random() * 10);
        }
        float amp = movingYaw != null ? 6f : 3f;
        float targetYaw = com.dshmc.brain.Look.wrap(lookBaseYaw
                + com.dshmc.brain.Look.walkYawOffset(now / 50, lookPhase, amp));
        float targetPitch = movingYaw != null
                ? 0.6f * lookPitch + 0.4f * com.dshmc.brain.Look.walkPitch(now / 50, lookPhase)
                : lookPitch;
        lookYaw = com.dshmc.brain.Look.approach(lookYaw, targetYaw, 6f);
        lookPitch = com.dshmc.brain.Look.approach(lookPitch, targetPitch, 4f);
        applyLook(p);
        lookPitchMin = Math.min(lookPitchMin, lookPitch);
        lookPitchMax = Math.max(lookPitchMax, lookPitch);
    }

    private static void applyLook(ServerPlayer p) {
        p.setYRot(lookYaw);
        p.setYHeadRot(lookYaw);
        p.setXRot(lookPitch);
    }
    private static long approachDeadline = 0;
    private static int approachStuck = 0;
    /** 水平到多近算到位（拾取要 1.1 以内才稳） */
    private static double approachStopDist = 1.0;

    /** 走向一个精确坐标（最后 1~2 格用，不走 A*）。 */
    public static void approach(ServerPlayer p, double x, double y, double z) {
        approachTarget = new Vec3(x, y, z);
        approachDeadline = System.currentTimeMillis() + 6000;
        approachStuck = 0;
        approachStopDist = 1.0;
        lastPos = p.position();
    }

    public static boolean isApproaching() {
        return approachTarget != null;
    }

    public static void stopApproach() {
        approachTarget = null;
        approachStuck = 0;
    }

    /**
     * 路径下一步是门/栅栏门：右键打开（1.5 秒内不重复开，防止开-关-开）。
     *
     * @return true = 本轮被开门占用，调用方先别走
     */
    private static boolean openDoorOnPath(ServerPlayer p, BlockPos node) {
        ServerLevel level = (ServerLevel) p.level();
        long now = System.currentTimeMillis();
        for (BlockPos q : new BlockPos[]{node, node.above()}) {
            String id = idAt(level, q);
            if (!id.endsWith("_door") && !id.endsWith("_fence_gate")) continue;
            var st = level.getBlockState(q);
            boolean open;
            if (st.getBlock() instanceof net.minecraft.world.level.block.DoorBlock) {
                open = st.getValue(net.minecraft.world.level.block.DoorBlock.OPEN);
            } else if (st.getBlock() instanceof net.minecraft.world.level.block.FenceGateBlock) {
                open = st.getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN);
            } else {
                open = false;
            }
            if (open) continue;   // 已经开着就继续走，别反复右键
            if (lastDoor != null && lastDoorAt > 0
                    && Math.abs(lastDoor.getX() - q.getX()) <= 1
                    && Math.abs(lastDoor.getY() - q.getY()) <= 1
                    && Math.abs(lastDoor.getZ() - q.getZ()) <= 1
                    && now - lastDoorAt < 1500) {
                continue;
            }
            if (!com.dshmc.server.ServerInteract.canReach(p, q)) continue;
            boolean ok = com.dshmc.server.ServerInteract.useBlock(p, q,
                    net.minecraft.core.Direction.UP);
            lastDoor = q;
            lastDoorAt = now;
            if (ok) {
                Log.info("[DOOR] 打开 " + id + " @ " + q.toShortString());
                return true;
            }
        }
        return false;
    }

    /**
     * 脚下是岩浆就先铺路（Mojang 的 mob 没有这个能力，我们有）。
     *
     * @return true = 本轮被搭桥占用（或已放弃），调用方不要再走
     */
    private static boolean bridgeIfNeeded(ServerPlayer p, BlockPos node) {
        ServerLevel level = (ServerLevel) p.level();
        BlockPos support = node.below();
        if (!"lava".equals(idAt(level, support))) return false;
        if (support.distToCenterSqr(p.position()) > 20) return false;  // 还够不着，先走近
        String block = com.dshmc.server.ServerInteract.firstNonFlammable(p);
        if (block == null) {
            Log.info("[BRIDGE] 没有不可燃方块，放弃这条路");
            stop(p);
            return true;
        }
        com.dshmc.server.ServerInteract.holdBlock(p, block);
        for (net.minecraft.core.Direction face : new net.minecraft.core.Direction[]{
                net.minecraft.core.Direction.UP, net.minecraft.core.Direction.NORTH,
                net.minecraft.core.Direction.SOUTH, net.minecraft.core.Direction.WEST,
                net.minecraft.core.Direction.EAST}) {
            BlockPos against = support.relative(face.getOpposite());
            if (against.equals(support)) continue;
            if (level.getBlockState(against).isAir()) continue;
            if (place(p, support, face)) {
                Log.info("[BRIDGE] 铺 " + block + " @ " + support.toShortString());
                return true;
            }
        }
        Log.info("[BRIDGE] 铺不进去 @ " + support.toShortString());
        return false;
    }

    /** 水/岩浆/火/仙人掌：为了捡一件东西走进去不值得 */
    private static boolean isDangerous(String id) {
        return id.equals("water") || id.equals("lava") || id.equals("fire")
                || id.equals("soul_fire") || id.equals("magma_block") || id.equals("cactus");
    }

    private static void tickApproach(ServerPlayer p) {
        Vec3 t = approachTarget;
        if (t == null) return;
        long now = System.currentTimeMillis();
        if (now > approachDeadline) {
            Log.info("[APPROACH] 超时放弃 " + fmtPos(t.x, t.y, t.z));
            stopApproach();
            return;
        }
        double dx = t.x - p.getX();
        double dz = t.z - p.getZ();
        double dy = t.y - p.getY();
        double flat = Math.hypot(dx, dz);
        if (flat <= approachStopDist && Math.abs(dy) <= 1.5) {
            Log.info("[APPROACH] 到位 dist=" + String.format("%.2f", flat));
            stopApproach();
            return;
        }
        // 前方是危险方块就别走（掉落物掉进水里/岩浆里就放弃）
        double ux = flat > 1e-6 ? dx / flat : 0;
        double uz = flat > 1e-6 ? dz / flat : 0;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos ahead = new BlockPos(
                (int) Math.floor(p.getX() + ux * 0.9),
                p.blockPosition().getY(),
                (int) Math.floor(p.getZ() + uz * 0.9));
        if (isDangerous(idAt(level, ahead)) || isDangerous(idAt(level, ahead.below()))) {
            Log.info("[APPROACH] 前方是危险方块，放弃 " + fmtPos(t.x, t.y, t.z));
            stopApproach();
            return;
        }

        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        p.setYRot(yaw);
        p.setYHeadRot(yaw);
        double step = Math.min(STEP, Math.max(0.05, flat));
        double my = 0;
        if (dy > 0.5) my = 0.30;
        else if (dy < -0.5) my = -0.40;
        Vec3 before = p.position();
        p.move(MoverType.SELF, new Vec3(ux * step, my, uz * step));
        double moved = Math.hypot(p.getX() - before.x, p.getZ() - before.z)
                + Math.abs(p.getY() - before.y);
        if (moved < 0.02) {
            approachStuck++;
            if (approachStuck >= 10) {
                Log.info("[APPROACH] 推不动，放弃 " + fmtPos(t.x, t.y, t.z));
                stopApproach();
            }
        } else {
            approachStuck = 0;
        }
    }

    private static String fmtPos(double x, double y, double z) {
        return "@" + (int) x + "," + (int) y + "," + (int) z;
    }

    /* ------------------------------ 保命动作 ------------------------------ */

    /**
     * 从威胁身边跑开（L0 FLEE）。
     *
     * 背对威胁 ±60° 里试 5 个方向、各走 10 格；走通一条就算脱身。
     * 旧版服务端执行层里 FLEE 只会打一行「还没接到」然后返回失败 ——
     * 濒死反射因此每 500ms 空转一次，人原地不动（实测 MCS 日志刷了 26 次）。
     */
    public static boolean fleeFrom(ServerPlayer p, Entity threat) {
        double ax = p.getX() - threat.getX();
        double az = p.getZ() - threat.getZ();
        if (Math.abs(ax) < 1e-6 && Math.abs(az) < 1e-6) {
            ax = 1;
            az = 0;
        }
        double base = Math.atan2(az, ax);
        for (int i = -2; i <= 2; i++) {
            double ang = base + i * (Math.PI / 6);
            int tx = (int) Math.round(p.getX() + Math.cos(ang) * 10);
            int tz = (int) Math.round(p.getZ() + Math.sin(ang) * 10);
            if (walkTo(p, tx, (int) p.getY(), tz, 48, 20)) {  // 逃跑目标 10 格：给 20ms 预算
                Log.info("[FLEE] 远离威胁 → " + tx + "," + tz);
                return true;
            }
        }
        // 长距离都不行（被墙/坑围住）：试 5 格短逃
        for (int i = -2; i <= 2; i++) {
            double ang = base + i * (Math.PI / 6);
            int tx = (int) Math.round(p.getX() + Math.cos(ang) * 5);
            int tz = (int) Math.round(p.getZ() + Math.sin(ang) * 5);
            if (walkTo(p, tx, (int) p.getY(), tz, 32, 12)) {
                Log.info("[FLEE] 短逃 → " + tx + "," + tz);
                return true;
            }
        }
        // 最后兜底：贴脸威胁且背包有方块 → 垫高（近战怪打不到）
        if (threat.distanceToSqr(p) < 16 && startPillar(p)) {
            Log.info("[FLEE] 无路可逃，垫高躲怪");
            return true;
        }
        Log.info("[FLEE] 找不到逃跑路线");
        return false;
    }

    /**
     * 找一个"能站、且 10 格内没有怪"的落点（重生被怪围时逃出去用）。
     * 从 8 格开始每 4 格扩一圈，最多到 radius；找不到返回 null。
     */
    public static BlockPos findSafeSpot(ServerPlayer p, int radius) {
        if (p == null) return null;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos origin = p.blockPosition();
        for (int r = 8; r <= Math.max(8, radius); r += 4) {
            for (int i = 0; i < 16; i++) {
                double ang = i * Math.PI * 2 / 16;
                int x = origin.getX() + (int) Math.round(Math.cos(ang) * r);
                int z = origin.getZ() + (int) Math.round(Math.sin(ang) * r);
                BlockPos feet = AStar.findFeet(voxels(level), x, z, origin.getY());
                if (feet == null) continue;
                String below = idAt(level, feet.below());
                if ("air".equals(below) || "water".equals(below) || "lava".equals(below)) continue;
                if (!"air".equals(idAt(level, feet))) continue;
                if (!"air".equals(idAt(level, feet.above()))) continue;
                var box = new net.minecraft.world.phys.AABB(feet).inflate(10);
                if (!level.getEntitiesOfClass(
                        net.minecraft.world.entity.monster.Monster.class, box).isEmpty()) continue;
                return feet;
            }
        }
        return null;
    }

    /** 离开危险（脚下岩浆/火等）：8 个方向里第一个安全、能站的落点。 */
    public static boolean escapeDanger(ServerPlayer p, double dist) {
        ServerLevel level = (ServerLevel) p.level();
        BlockPos base = p.blockPosition();
        int d = Math.max(2, Math.min(10, (int) Math.round(dist)));
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        for (int[] dir : dirs) {
            BlockPos t = base.offset(dir[0] * d, 0, dir[1] * d);
            BlockPos feet = AStar.findFeet(voxels(level), t.getX(), t.getZ(), base.getY());
            if (feet == null) continue;
            if (isDangerous(idAt(level, feet.below())) || isDangerous(idAt(level, feet))
                    || isDangerous(idAt(level, feet.above()))) continue;
            if (walkTo(p, feet.getX(), feet.getY(), feet.getZ(), 32)) {
                Log.info("[MOVE_AWAY] 离开危险 → " + feet.toShortString());
                return true;
            }
        }
        Log.info("[MOVE_AWAY] 周围没有安全落点");
        return false;
    }

    /** 溺水/泡水自救：挖开头顶实心（冰/叶子）→ 上浮 → 横向找开放水面。 */
    public static boolean swimUp(ServerPlayer p) {
        if (p == null) return false;
        if (!p.isInWater()) return true;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos feet = p.blockPosition();
        // 1) 头顶 1~4 格有实心（常见：冰面、树叶、船底）：先挖开
        for (int dy = 1; dy <= 4; dy++) {
            BlockPos b = feet.above(dy);
            String id = idAt(level, b);
            if ("water".equals(id) || "air".equals(id) || "cave_air".equals(id)) continue;
            if (dig(p, b)) {
                Log.info("[SWIM] 挖开头顶 " + b.toShortString() + " id=" + id);
                return true;
            }
            break;
        }
        // 2) 正常上浮
        p.move(MoverType.SELF, new Vec3(0, 0.35, 0));
        if (!p.isInWater() || p.getAirSupply() > 100) return true;
        // 3) 上不去时横向找"这一列上方能透气"的方向（避免在冰下原地淹死）
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : dirs) {
            BlockPos side = feet.offset(d[0], 0, d[1]);
            boolean open = false;
            for (int dy = 1; dy <= 4; dy++) {
                String id = idAt(level, side.above(dy));
                if ("air".equals(id) || "cave_air".equals(id)) { open = true; break; }
                if (!"water".equals(id)) break;   // 又是实心，换方向
            }
            if (!open) continue;
            p.move(MoverType.SELF, new Vec3(d[0] * 0.3, 0.1, d[1] * 0.3));
            return true;
        }
        return false;
    }

    /** 这一格能不能站（脚 + 头是空气，脚下有实心） */
    private static boolean canStandAt(ServerLevel level, BlockPos feet) {
        if (!passableForBody(idAt(level, feet)) || !passableForBody(idAt(level, feet.above()))) {
            return false;
        }
        return !"air".equals(idAt(level, feet.below()));
    }

    /* ------------------------------ 垫方块爬坑 ------------------------------ */

    public static boolean isPillarActive() {
        return pillarActive;
    }

    /** 她是不是被困住了：四个水平方向都站不住，且头顶也站不上去 */
    public static boolean isTrapped(ServerPlayer p) {
        if (p == null) return false;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos feet = p.blockPosition();
        for (int[] d : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
            if (canStandAt(level, feet.offset(d[0], 0, d[1]))) return false;
        }
        return !canStandAt(level, feet.above()) && !canStandAt(level, feet.above(2));
    }

    /** 开始垫高（材料从背包里自动找不可燃方块；没有就 false） */
    public static boolean startPillar(ServerPlayer p) {
        if (p == null || pillarActive) return false;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos feet = p.blockPosition();
        if (!passableForBody(idAt(level, feet.above()))
                || !passableForBody(idAt(level, feet.above(2)))) {
            Log.info("[PILLAR] 头顶不够，垫不了");
            return false;
        }
        String block = ServerInteract.firstNonFlammable(p);
        if (block == null) {
            Log.info("[PILLAR] 没有可垫的方块");
            return false;
        }
        ServerInteract.holdBlock(p, block);
        stop(p);
        pillarActive = true;
        pillarPhase = 0;
        pillarSteps = 0;
        pillarBase = null;
        pillarStartedAt = System.currentTimeMillis();
        Log.info("[PILLAR] 开始垫高 @" + feet.toShortString() + " 材料=" + block);
        return true;
    }

    public static void stopPillar() {
        pillarActive = false;
        pillarPhase = 0;
        pillarBase = null;
    }

    /** 站着被困 → 自动试着垫出去（10s 只试一次，失败不刷屏） */
    private static void maybeAutoPillar(ServerPlayer p) {
        long now = System.currentTimeMillis();
        if (now < nextAutoPillarAt || !p.onGround() || !isTrapped(p)) return;
        if (ServerInteract.firstNonFlammable(p) == null) {
            nextAutoPillarAt = now + 15_000;
            return;
        }
        // 无论成功失败都要退避，否则"头顶不够"会每 tick 刷（实测 50ms 一次）
        startPillar(p);
        nextAutoPillarAt = now + 5_000;
    }

    private static void tickPillar(ServerPlayer p) {
        long now = System.currentTimeMillis();
        if (now - pillarStartedAt > PILLAR_TIMEOUT_MS || pillarSteps > PILLAR_MAX_STEPS) {
            Log.info("[PILLAR] 结束（步=" + pillarSteps + "，超时/到顶）");
            stopPillar();
            return;
        }
        if (pillarPhase == 0) {
            if (!p.onGround()) return;
            pillarBase = p.blockPosition();
            p.jumpFromGround();
            pillarPhase = 1;
            return;
        }
        if (pillarPhase == 1) {
            double dy = p.getY() - pillarBase.getY();
            // 🔴 必须等脚离地超过 1 格：方块要放进"脚下那格"，脚还在格子里时
            //    服务端会认为被玩家占据（实测 useItemOn 返回 FAIL）。跳跃最高约 1.25 格，
            //    所以窗口是 dy ∈ [1.0, 1.35]。
            if (dy >= 1.0 && dy <= 1.35) {
                if (place(p, pillarBase, net.minecraft.core.Direction.UP)) {
                    pillarSteps++;
                    pillarPhase = 2;
                    Log.info("[PILLAR] 第 " + pillarSteps + " 格 ok @" + pillarBase.toShortString());
                } else if (dy > 1.3) {
                    Log.info("[PILLAR] 放块失败 @" + pillarBase.toShortString());
                    stopPillar();
                }
            }
            return;
        }
        // 等落地：踩上去了就判断还要不要继续
        if (p.onGround()) {
            if (p.blockPosition().getY() > pillarBase.getY()) {
                if (isTrapped(p) && pillarSteps <= PILLAR_MAX_STEPS) {
                    pillarPhase = 0;
                } else {
                    Log.info("[PILLAR] 出来了 @" + p.blockPosition().toShortString());
                    stopPillar();
                }
            } else {
                pillarPhase = 1;   // 没踩上去，继续放
            }
        }
    }

    /** 身体能穿过的：空气、可打开的门/栅栏门 */
    private static boolean passableForBody(String id) {
        return "air".equals(id) || id.endsWith("_door") || id.endsWith("_fence_gate");
    }

    /* ------------------------------ 基础动作原语 ------------------------------ */

    /** 朝向 → 水平四方向（MC yaw：0=+Z，-90=+X） */
    public static Direction facingDir(ServerPlayer p) {
        double yaw = Math.toRadians(p.getYRot());
        double dx = -Math.sin(yaw);
        double dz = Math.cos(yaw);
        if (Math.abs(dx) > Math.abs(dz)) return dx > 0 ? Direction.EAST : Direction.WEST;
        return dz > 0 ? Direction.SOUTH : Direction.NORTH;
    }

    /**
     * 在面前"缺口"上搭一格桥面（桥面在脚下一层，人踩上去）。
     * 只有面前确实是空缺口、且手上有不可燃方块才做；点当前脚下块的侧面放置。
     */
    public static boolean bridgeAhead(ServerPlayer p) {
        if (p == null || !p.onGround()) return false;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos feet = p.blockPosition();
        Direction dir = facingDir(p);
        BlockPos bridge = feet.below().relative(dir);
        BlockPos frontFeet = feet.relative(dir);
        if (!level.getBlockState(bridge).isAir()) return false;
        if (!level.getBlockState(bridge.below()).isAir()) return false;   // 只有缺口才搭
        if (!level.getBlockState(frontFeet).isAir()) return false;
        if (!level.getBlockState(frontFeet.above()).isAir()) return false;
        String block = ServerInteract.firstNonFlammable(p);
        if (block == null) return false;
        ServerInteract.holdBlock(p, block);
        boolean ok = place(p, bridge, dir);
        if (ok) Log.info("[BRIDGE] 搭桥 @" + bridge.toShortString());
        return ok;
    }

    /** 水/岩浆不能往下挖 */
    private static boolean liquid(String id) {
        return "water".equals(id) || "lava".equals(id);
    }

    /**
     * 向下挖一阶台阶：挖面前脚部方块 + 面前下方方块，然后前进一格（会掉 1 格）。
     * 用于阶梯矿道；每次只下一阶。
     */
    /**
     * 只挖"下一个台阶"的方块（面前脚部 + 面前下方），不负责走过去。
     * 给自检/组合动作复用；digStairDown = 挖 + 走过去。
     */
    public static boolean digStairBlock(ServerPlayer p) {
        if (p == null) return false;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos feet = p.blockPosition();
        Direction dir = facingDir(p);
        BlockPos front = feet.relative(dir);
        String a = idAt(level, front);
        String b = idAt(level, front.below());
        if (liquid(a) || liquid(b)) {
            Log.info("[STAIR] 前面是液体，放弃 " + front);
            return false;
        }
        if (!"air".equals(a)) {
            if (!dig(p, front)) {
                Log.info("[STAIR] 挖脚部失败 " + front + " id=" + a);
                return false;
            }
        }
        if (!"air".equals(b)) {
            if (!dig(p, front.below())) {
                Log.info("[STAIR] 挖下方失败 " + front.below() + " id=" + b);
                return false;
            }
        }
        return true;
    }

    /** 目标在正下方时直接往下挖一格（服务端没有重力，挖完把脚放下 1 格）。 */
    public static boolean digDownOne(ServerPlayer p) {
        if (p == null || !p.onGround()) return false;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos below = p.blockPosition().below();
        String id = idAt(level, below);
        if (liquid(id)) return false;
        if (!dig(p, below)) return false;
        p.setPos(p.getX(), p.getY() - 1.0, p.getZ());
        p.setDeltaMovement(0, 0, 0);
        return true;
    }

    /** 向下挖一阶台阶并向前走一格（挖 + 走）。 */
    public static boolean digStairDown(ServerPlayer p) {
        if (p == null || !p.onGround()) return false;
        BlockPos front = p.blockPosition().relative(facingDir(p));
        if (!digStairBlock(p)) return false;
        boolean ok = walkTo(p, front.getX(), front.getY() - 1, front.getZ(), 32, 10);
        if (!ok) Log.info("[STAIR] 前进失败 front=" + front.below()
                + " feetNow=" + p.blockPosition());
        // 服务端假玩家没有重力：走完还站在上一格时，把脚放到挖空的台阶里
        if (ok && p.blockPosition().getY() > front.getY() - 1) {
            p.setPos(front.getX() + 0.5, front.getY() - 1.0, front.getZ() + 0.5);
            p.setDeltaMovement(0, 0, 0);
        }
        return ok;
    }

    /* ------------------------------ 挖 / 放 / 用 / 打 ------------------------------ */

    /** 挖一个方块（服务端权威：走 ServerPlayerGameMode，掉落物正常生成） */
    public static boolean dig(ServerPlayer p, BlockPos pos) {
        try {
            // 朝向要看它一眼，否则某些方块（朝向上的）交互会怪
            p.lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.EYES,
                    Vec3.atCenterOf(pos));
            holdLook(p, p.getYRot(), p.getXRot(), 600);
            return p.gameMode.destroyBlock(pos);
        } catch (Throwable t) {
            Log.warn("挖掘失败 " + pos + "：" + t);
            return false;
        }
    }

    /** 在 pos 的某个面放手上的方块 */
    public static boolean place(ServerPlayer p, BlockPos pos, net.minecraft.core.Direction face) {
        try {
            var stack = p.getMainHandItem();
            BlockPos against = pos.relative(face.getOpposite());
            Vec3 hitVec = Vec3.atCenterOf(against).add(
                    face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
            BlockHitResult hit = new BlockHitResult(hitVec, face, against, false);
            var r = p.gameMode.useItemOn(p, (ServerLevel) p.level(), stack, InteractionHand.MAIN_HAND, hit);
            return r.consumesAction();
        } catch (Throwable t) {
            Log.warn("放置失败 " + pos + "：" + t);
            return false;
        }
    }

    /** 用手上的东西（吃东西、拉弓、放船…） */
    public static boolean use(ServerPlayer p) {
        try {
            var r = p.gameMode.useItem(p, (ServerLevel) p.level(), p.getMainHandItem(),
                    InteractionHand.MAIN_HAND);
            return r.consumesAction();
        } catch (Throwable t) {
            Log.warn("使用失败：" + t);
            return false;
        }
    }

    /** 打目标 */
    public static boolean attack(ServerPlayer p, Entity target) {
        try {
            if (target == null || !target.isAlive()) return false;
            p.lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.EYES, target.position());
            holdLook(p, p.getYRot(), p.getXRot(), 400);
            p.attack(target);
            return true;
        } catch (Throwable t) {
            Log.warn("攻击失败：" + t);
            return false;
        }
    }

    /**
     * 找最近的某类方块，**限定在够得着的范围内**。
     *
     * 🔴 为什么要限距离：以前只按"最近的"挑，结果挑到脚下 6 格深的石头 ——
     *    她够不着，走过去也走不到（那格是实心的），于是一条也挖不了。
     *    玩家真实的做法是"先挖看得见的"，所以这里优先返回伸手能碰到的。
     */
    public static BlockPos findNearestInReach(ServerPlayer p, String id, int radius, double reach) {
        ServerLevel level = (ServerLevel) p.level();
        BlockPos base = p.blockPosition();
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        Vec3 eye = p.getEyePosition();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos q = base.offset(dx, dy, dz);
                    if (!idAt(level, q).equals(id)) continue;
                    double d = Math.sqrt(q.distToCenterSqr(eye));
                    if (d > reach) continue;
                    if (d < bestD) {
                        bestD = d;
                        best = q;
                    }
                }
            }
        }
        return best;
    }

    /** 找最近的某类方块（不限距离，用于"先走过去"） */
    public static BlockPos findNearest(ServerPlayer p, String id, int radius) {
        ServerLevel level = (ServerLevel) p.level();
        BlockPos base = p.blockPosition();
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos q = base.offset(dx, dy, dz);
                    if (!idAt(level, q).equals(id)) continue;
                    double d = q.distToCenterSqr(p.position());
                    if (d < bestD) {
                        bestD = d;
                        best = q;
                    }
                }
            }
        }
        return best;
    }

    /** 找最近的实体 */
    public static Entity findNearestEntity(ServerPlayer p, Class<? extends Entity> type, double radius) {
        AABB box = p.getBoundingBox().inflate(radius);
        Entity best = null;
        double bestD = Double.MAX_VALUE;
        for (Entity e : p.level().getEntities(p, box)) {
            if (!type.isInstance(e)) continue;
            double d = e.distanceToSqr(p);
            if (d < bestD) {
                bestD = d;
                best = e;
            }
        }
        return best;
    }

    /* ------------------------------ 帮助 ------------------------------ */

    /** 给 A* 用的体素读取器（服务端版，和客户端版同一份算法） */
    public static AStar.Voxels voxels(ServerLevel level) {
        return (x, y, z) -> idAt(level, new BlockPos(x, y, z));
    }

    /** 读一个位置的方块 id（裸名）。公开给 Snapshot 用。 */
    public static String idAt(ServerLevel level, BlockPos p) {
        var bs = level.getBlockState(p);
        if (bs.isAir()) return "air";
        return BuiltInRegistries.BLOCK.getKey(bs.getBlock()).toString().replace("minecraft:", "");
    }
}
