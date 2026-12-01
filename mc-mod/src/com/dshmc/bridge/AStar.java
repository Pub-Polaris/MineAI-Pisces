package com.dshmc.bridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

import net.minecraft.core.BlockPos;

/**
 * 自写 A* 寻路（Baritone 不在时的替代）。
 *
 * 🔴 设计要点：**不直接依赖 Minecraft**。
 *    世界访问抽成 {@link Voxels} 接口，这样：
 *      · 游戏里 → 传一个读 mc.level 的 lambda
 *      · 测试里 → 传一个假的体素网格（map of "x,y,z" → 方块名）
 *    以前这里是 `Minecraft mc` + `mc.level.getBlockState(...)`，
 *    结果 A* 的每个 bug（分支爆炸、目标高度、standable 太严）都只能
 *    **装进游戏 → 重启 30 秒 → 看日志** 才能发现。现在可以 1 秒跑一遍。
 *
 * 算法：3D 网格 A*，8 方向 + 上下一格，不落水、不掉超过 1 格。
 * 两段式：先只走空气（快），走不通再允许挖穿（慢）。
 */
public final class AStar {

    private AStar() {}

    /** 世界访问的最小接口：给坐标，返回方块 id（不带 minecraft: 前缀），空气返回 "air" */
    public interface Voxels {
        String idAt(int x, int y, int z);
    }

    /** 目标被判为到达的距离（格） */
    public static final double ARRIVE_DIST = 0.6;

    /** 8 个水平方向 */
    private static final int[][] H_DIRS = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1},
            {1, 1}, {1, -1}, {-1, 1}, {-1, -1},
    };

    // ---------------------------------------------------------------- 方块分类 ---

    private static String idAt(Voxels w, BlockPos p) {
        return w.idAt(p.getX(), p.getY(), p.getZ());
    }

    private static boolean isAir(Voxels w, BlockPos p) {
        return "air".equals(idAt(w, p));
    }

    /** 可以无脑挖穿的软方块 */
    private static boolean isSoft(String id) {
        return id.endsWith("_leaves") || id.endsWith("_log") || id.endsWith("_planks")
                || id.equals("short_grass") || id.equals("tall_grass") || id.equals("fern")
                || id.equals("snow") || id.equals("vine") || id.endsWith("_sapling")
                || id.equals("dandelion") || id.equals("poppy")
                || id.equals("dead_bush") || id.equals("sugar_cane") || id.equals("lily_pad");
    }

    /**
     * 可以挖穿但**代价高**的方块：土、沙、石。
     *
     * 🔴 为什么必须允许：一开始把 dirt/stone 都当墙，结果她站在自己屋里，
     *    四周都是石头和土 —— A* 直接返回空路径，连门口都走不出去。
     *    真玩家也是这么干的：没路就挖开。但代价设高，有路时优先绕。
     */
    private static boolean isDiggable(String id) {
        return id.equals("dirt") || id.equals("grass_block") || id.equals("coarse_dirt")
                || id.equals("sand") || id.equals("red_sand") || id.equals("gravel")
                || id.equals("stone") || id.equals("cobblestone") || id.equals("deepslate")
                || id.equals("andesite") || id.equals("diorite") || id.equals("granite")
                || id.equals("tuff") || id.equals("calcite") || id.equals("clay")
                || id.endsWith("_ore") || id.equals("snow_block") || id.equals("moss_block");
    }

    /** 绝对过不去的（水/门/铁栏）；岩浆单独处理（默认不可走，搭桥模式才允许） */
    private static boolean isBlocking(String id) {
        return id.equals("water") || id.equals("iron_bars");
    }

    /* ------------------------------------------------------------ 危险分类 --- */

    /** 危险类型（对齐原版 BlockPathTypes 的思路：DAMAGE 可绕可过，LAVA 绝对危险） */
    enum Hazard { NONE, WATER, DAMAGE, LAVA }

    static Hazard hazardOf(String id) {
        if (id == null) return Hazard.NONE;
        return switch (id) {
            case "lava" -> Hazard.LAVA;
            case "water" -> Hazard.WATER;
            case "cactus", "magma_block", "sweet_berry_bush", "powder_snow",
                    "campfire", "soul_campfire", "fire", "soul_fire" -> Hazard.DAMAGE;
            default -> Hazard.NONE;
        };
    }

    private static double digCost(String id) {
        if (id.equals("dirt") || id.equals("grass_block") || id.equals("sand")
                || id.equals("gravel") || id.equals("clay")) return 4.0;
        if (id.endsWith("_leaves") || id.equals("snow_block")) return 2.0;
        return 14.0; // 石头类
    }

    // ---------------------------------------------------------------- 通行判定 ---

    /**
     * 能走吗（脚下有支撑、身体两格能空出来、不是水）。
     *
     * @param allowDig 是否允许"挖开也能走"。false 时只认空气。
     */
    static boolean standable(Voxels w, BlockPos feet, boolean allowDig) {
        BlockPos below = feet.below();
        if (isAir(w, below)) return false;
        String under = idAt(w, below);
        if (isBlocking(under)) return false;
        for (BlockPos b : new BlockPos[]{feet, feet.above()}) {
            String id = idAt(w, b);
            if ("air".equals(id)) continue;
            if (isBlocking(id)) return false;
            if (isSoft(id)) continue;
            if (allowDig && isDiggable(id)) continue;
            return false;
        }
        return true;
    }

    /**
     * 严格站位：身体两格必须是**空气**（不是"能挖开"）。
     * 用于选目标点 —— 目标得是真正站着的地方，不是一整根泥土柱。
     */
    static boolean standableStrict(Voxels w, BlockPos feet) {
        if (isAir(w, feet.below())) return false;
        if (isBlocking(idAt(w, feet.below()))) return false;
        if (hazardOf(idAt(w, feet.below())) == Hazard.LAVA) return false;
        if (!isAir(w, feet)) return false;
        if (!isAir(w, feet.above())) return false;
        return true;
    }

    /**
     * 只认空气的站位判定 —— 给**只走路、不挖方块**的执行层用。
     *
     * 🔴 为什么不能复用 {@link #standable}(allowDig=false)：
     *    那个判定把树叶/原木/草当成"软方块、可以穿过"（`isSoft`），于是 A* 会把
     *    路径规划到**树冠里**。但服务端的移动是 `Entity.move()` —— 树叶有碰撞体积，
     *    她一步也走不进去。表现就是「路径规划成功、原地 [FOLLOW] moved=0.000」，
     *    卡 12 tick 触发 UNSTICK、nodeIdx++ 跳节点，然后重规划，无限循环。
     *    实测日志：500ms 一轮 [WALK]，节点索引每次都不一样，人一直在 7,70,97。
     */
    private static boolean standableAir(Voxels w, BlockPos feet) {
        return standableAir(w, feet, false);
    }

    /**
     * 只认空气的站位判定（带危险类型）。
     *
     * @param allowBridge 允许"脚下是岩浆"的节点（执行层会先铺一块不可燃方块）
     */
    private static boolean standableAir(Voxels w, BlockPos feet, boolean allowBridge) {
        BlockPos below = feet.below();
        String under = idAt(w, below);
        if (isAir(w, below)) return false;
        Hazard h = hazardOf(under);
        if (h == Hazard.LAVA) {
            if (!allowBridge) return false;
        } else if (isBlocking(under)) {
            return false;
        }
        // 门/栅栏门：执行层会右键打开；A* 允许穿过去（否则"屋里有门"永远进不了屋）
        if (!canPassThrough(idAt(w, feet))) return false;
        if (!canPassThrough(idAt(w, feet.above()))) return false;
        return true;
    }

    /** 身体两格可穿过：空气、危险非固体、或可打开的门/栅栏门 */
    private static boolean canPassThrough(String id) {
        if ("air".equals(id)) return true;
        if (id.endsWith("_door") || id.endsWith("_fence_gate")) return true;
        return hazardOf(id) != Hazard.NONE;
    }

    /**
     * 危险代价（对齐原版 malus 思路 + 我们的"能搭方块"扩展）。
     *
     * 轻危险（DAMAGE/WATER）不是禁行，而是加代价：路径会自然绕开；
     * 岩浆默认禁行，搭桥模式下每格 +25（= 放一块砖的代价）。
     */
    static double hazardCost(Voxels w, BlockPos feet, boolean allowBridge) {
        double cost = 0;
        Hazard under = hazardOf(idAt(w, feet.below()));
        if (under == Hazard.LAVA) {
            if (!allowBridge) return Double.MAX_VALUE;
            cost += 25;                     // 铺一块砖
        } else if (under == Hazard.DAMAGE) {
            cost += 12;                     // 站在岩浆块/仙人掌上：能过但很痛
        }
        for (BlockPos b : new BlockPos[]{feet, feet.above()}) {
            Hazard h = hazardOf(idAt(w, b));
            if (h == Hazard.LAVA) return Double.MAX_VALUE;
            if (h == Hazard.DAMAGE) cost += 15;
        }
        // +0.5 格余量：四周（同层）有危险就加代价，路径自然保持距离
        for (int[] d : H_DIRS) {
            BlockPos side = feet.offset(d[0], 0, d[1]);
            Hazard h = hazardOf(idAt(w, side));
            if (h == Hazard.LAVA) cost += 30;
            else if (h == Hazard.DAMAGE) cost += 6;
            else if (h == Hazard.WATER) cost += 3;
        }
        return cost;
    }

    /** 站到这一格需要挖掉哪些方块 */
    static List<BlockPos> toBreak(Voxels w, BlockPos feet) {
        List<BlockPos> out = new ArrayList<>(2);
        for (BlockPos b : new BlockPos[]{feet, feet.above()}) {
            String id = idAt(w, b);
            if ("air".equals(id)) continue;
            if (isSoft(id) || isDiggable(id)) out.add(b);
        }
        return out;
    }

    // ---------------------------------------------------------------- 选目标高度 ---

    /**
     * 找 (x,z) 这一列上"能站"的高度。
     *
     * 🔴 为什么必须有：`goto x z` 不带 y 时，以前直接拿**她当前的 y** 当目标高度。
     *    目标点的地面高度和她脚下经常不一样，于是算出来那格是实心泥土 →
     *    A* 认为终点不可站 → 永远空路径。表现是"goto 返回 ok，但人一步不动"。
     *
     * 从 fromY 向上下交替扫（近的先试），返回第一个站得住的坐标；都没有返回 null。
     */
    public static BlockPos findFeet(Voxels w, int x, int z, int fromY) {
        if (w == null) return null;
        for (int d = 0; d <= 16; d++) {
            // 🔴 先往下找（地面），再往上：旧顺序先扫上方，会在树林里把目标定到树冠
            //    （实测夜间语料：target y 比她高 7~8 格，A* 直接 0ms no-path，闲逛全失败）
            if (d > 0) {
                BlockPos down = new BlockPos(x, fromY - d, z);
                if (standableStrict(w, down)) return down;
            }
            BlockPos up = new BlockPos(x, fromY + d, z);
            if (standableStrict(w, up)) return up;
        }
        return null;
    }

    // ---------------------------------------------------------------- 主搜索 ---

    /**
     * 单次寻路的时间预算（毫秒）。
     *
     * 🔴 这是**防止卡住游戏主线程的硬闸**，不是性能优化。
     *
     * 旧版固定 20000 + 80000 节点、没有任何时间上限。目标到不了时（被墙隔开、
     * 在树顶、隔着水）两段都会跑满 → 实测单次 **570ms**。而决策机每 500ms
     * 就换一个随机目标再跑一次，于是服务端 tick 直接落后 41 tick：
     * `Can't keep up! Is the server overloaded? Running 2064ms or 41 ticks behind`。
     *
     * 单人世界里服务端和你自己的客户端在同一个 JVM —— 服务端 tick 一卡，
     * 玩家的移动（服务端权威）就延迟，表现就是「按键要按住一两秒角色才动」。
     */
    public static final long DEFAULT_BUDGET_MS = 12;

    /**
     * 允许的坠落伤害预算（hp - 目标血量，默认 20-8=12）。
     * ServerActions.walkTo 前会按真实血量设置；测试可直接改。
     */
    public static int fallDamageBudget = 12;

    /** 每点坠落伤害折算成多少寻路代价 */
    private static final double FALL_DAMAGE_WEIGHT = 8.0;

    /** 一次搜索内的落点探测缓存（key = x,z,y,budget，满足用户建议的 cacheKey） */
    private static final Map<String, FallProbe.Landing> FALL_CACHE = new HashMap<>();

    private static String fallCacheKey(int x, int z, int fromY, int budget) {
        return x + "," + fromY + "," + z + "," + budget;
    }

    /** 候选方向没有 ±1 站台时：中心列优先、再 3×3，返回安全落点（带缓存） */
    private static FallProbe.Landing safeLandingFor(Voxels w, BlockPos pos, int[] d,
                                                     boolean allowDig, boolean allowBridge) {
        int budget = Math.max(0, fallDamageBudget);
        int cx = pos.getX() + d[0];
        int cz = pos.getZ() + d[1];
        String key = fallCacheKey(cx, cz, pos.getY(), budget);
        if (FALL_CACHE.containsKey(key)) return FALL_CACHE.get(key);
        FallProbe.Landing center = FallProbe.probeColumn(w, cx, cz, pos.getY());
        if (center != null && center.damage() <= budget) {
            FALL_CACHE.put(key, center);
            return center;
        }
        // 中心列不行才做完整 3×3（最多 9×16 次检查，只在"要掉下去"时发生）
        FallProbe.Result r = FallProbe.probe3x3(w, cx, cz, pos.getY(), 20, 20 - budget);
        FallProbe.Landing best = FallProbe.chooseBestLanding(r.safe(), cx, cz);
        FALL_CACHE.put(key, best);
        return best;
    }

    /** 上一次寻路的统计（给调用方打日志用；按线程隔离，服务端/客户端各一份） */
    public static final class Stats {
        public long ms;
        public int expanded;
        public boolean timedOut;
    }

    private static final ThreadLocal<Stats> LAST = ThreadLocal.withInitial(Stats::new);

    /** 最近一次 findPath 的耗时/是否超预算（只用于日志） */
    public static Stats lastStats() {
        return LAST.get();
    }

    /**
     * 从 from 规划到 to，返回路径（不含起点，含终点）。找不到返回空列表。
     */
    public static List<BlockPos> findPath(Voxels w, BlockPos from, BlockPos to, int maxDist) {
        return findPath(w, from, to, maxDist, DEFAULT_BUDGET_MS);
    }

    public static List<BlockPos> findPath(Voxels w, BlockPos from, BlockPos to, int maxDist,
                                          long budgetMs) {
        Stats st = LAST.get();
        st.expanded = 0;
        st.timedOut = false;
        st.ms = 0;
        long t0 = System.nanoTime();
        if (w == null) return Collections.emptyList();
        if (from.distSqr(to) > (long) maxDist * maxDist) return Collections.emptyList();

        // 节点上限按**真实距离**缩放。固定上限的坏处：目标越到不了，搜索越久 ——
        // 恰好是最贵的时候最愿意花钱。走路 20 格不该开 8 万个节点。
        int dist = (int) Math.ceil(Math.sqrt(from.distSqr(to)));
        long deadline = t0 + Math.max(1, budgetMs) * 1_000_000L;

        // 两段式：先只走空气（快），走不通再允许挖穿（慢）。
        // 挖穿会让整个石壁都可通行，分支数爆炸，所以它只在第一段失败、
        // 且**还有余量**时才跑。
        int fastNodes = Math.min(6000, 400 + dist * 100);
        List<BlockPos> fast = search(w, from, to, maxDist, false, fastNodes, deadline);
        if (!fast.isEmpty() || System.nanoTime() >= deadline) {
            st.ms = (System.nanoTime() - t0) / 1_000_000;
            return fast;
        }
        int digNodes = Math.min(12000, 800 + dist * 150);
        List<BlockPos> slow = search(w, from, to, maxDist, true, digNodes, deadline);
        st.ms = (System.nanoTime() - t0) / 1_000_000;
        return slow;
    }

    /**
     * 只规划**纯空气路径**（不挖方块）—— 给服务端假玩家用。
     *
     * 服务端执行层只会「走 + 跳」，不会挖方块。所以一条"允许挖穿"的路线
     * 她是执行不了的；规划出来只会让她撞墙。
     */
    public static List<BlockPos> findAirPath(Voxels w, BlockPos from, BlockPos to, int maxDist) {
        return findAirPath(w, from, to, maxDist, DEFAULT_BUDGET_MS);
    }

    /**
     * 带预算的纯空气路径。
     *
     * 🔴 用途：回家的路可能 30+ 格、穿树林/上坡，12ms 预算经常搜不完 →
     *    `no-path` 整夜"想回家但走不动"（实测 MCS 语料 86 次）。远处目标给 25–30ms，
     *    每 500ms 一次决策、单次 <50ms tick，不会把服务端拖住。
     */
    public static List<BlockPos> findAirPath(Voxels w, BlockPos from, BlockPos to, int maxDist,
                                             long budgetMs) {
        return findAirPath(w, from, to, maxDist, budgetMs, false);
    }

    /**
     * 带预算 + 危险代价 + 可选搭桥的纯空气路径。
     *
     * @param allowBridge 允许脚下是岩浆（执行层负责铺不可燃方块）
     */
    public static List<BlockPos> findAirPath(Voxels w, BlockPos from, BlockPos to, int maxDist,
                                             long budgetMs, boolean allowBridge) {
        Stats st = LAST.get();
        st.expanded = 0;
        st.timedOut = false;
        st.ms = 0;
        long t0 = System.nanoTime();
        if (w == null) return Collections.emptyList();
        if (from.distSqr(to) > (long) maxDist * maxDist) return Collections.emptyList();
        int dist = (int) Math.ceil(Math.sqrt(from.distSqr(to)));
        long deadline = t0 + Math.max(1, budgetMs) * 1_000_000L;
        int nodes = Math.min(8000, 400 + dist * 150);
        List<BlockPos> out = search(w, from, to, maxDist, false, nodes, deadline, allowBridge);
        st.ms = (System.nanoTime() - t0) / 1_000_000;
        return out;
    }

    static List<BlockPos> search(Voxels w, BlockPos from, BlockPos to, int maxDist,
                                 boolean allowDig, int maxNodes) {
        return search(w, from, to, maxDist, allowDig, maxNodes, Long.MAX_VALUE, false);
    }

    static List<BlockPos> search(Voxels w, BlockPos from, BlockPos to, int maxDist,
                                 boolean allowDig, int maxNodes, long deadlineNanos) {
        return search(w, from, to, maxDist, allowDig, maxNodes, deadlineNanos, false);
    }

    static List<BlockPos> search(Voxels w, BlockPos from, BlockPos to, int maxDist,
                                 boolean allowDig, int maxNodes, long deadlineNanos,
                                 boolean allowBridge) {
        Stats st = LAST.get();
        FALL_CACHE.clear();
        if (w == null) return Collections.emptyList();
        if (from.distSqr(to) > (long) maxDist * maxDist) return Collections.emptyList();

        Map<BlockPos, BlockPos> cameFrom = new HashMap<>();
        Map<BlockPos, Double> gScore = new HashMap<>();
        Set<BlockPos> closed = new HashSet<>();
        PriorityQueue<long[]> open = new PriorityQueue<>((a, b) -> Long.compare(a[1], b[1]));
        Map<Long, BlockPos> byHash = new HashMap<>();

        gScore.put(from, 0.0);
        double h0 = Math.sqrt(from.distSqr(to)) * 10;
        open.add(new long[]{from.asLong(), (long) (h0 * 100)});
        byHash.put(from.asLong(), from);

        int expanded = 0;
        while (!open.isEmpty() && expanded < maxNodes) {
            // 🔴 时间闸：每 128 个节点看一次表。宁可这次找不到路，也不能把
            //    服务端 tick（单人世界里等于玩家的操作延迟）拖到几百毫秒。
            if ((expanded & 127) == 0 && System.nanoTime() > deadlineNanos) {
                st.timedOut = true;
                st.expanded += expanded;
                return Collections.emptyList();
            }
            long[] cur = open.poll();
            BlockPos pos = byHash.get(cur[0]);
            if (pos == null || closed.contains(pos)) continue;
            closed.add(pos);
            expanded++;

            // 到达判定：水平与垂直都够近（用 distSqr <= 2 太严，改成水平 1 格内且垂直 1 格内）
            if (pos.distSqr(to) <= 2) {
                st.expanded += expanded;
                List<BlockPos> path = buildPath(cameFrom, pos);
                // 🔴 起点本身就在到达半径内（相邻 1 格）：buildPath 去掉起点后是空列表，
                //    调用方会误判成"找不到路"（stair-mine 实测：挖完下一阶走不过去）。
                //    这里补一个目标节点，让执行层真的走这一格。
                if (path.isEmpty() && !pos.equals(to)) path.add(to);
                return path;
            }

            double g = gScore.getOrDefault(pos, Double.MAX_VALUE);
            for (int[] d : H_DIRS) {
                boolean diag = d[0] != 0 && d[1] != 0;
                for (int dy = 1; dy >= -1; dy--) {
                    // 🔴 不允许"对角 + 上升"。执行层做不到 ——
                    //    斜跳需要绕开墙角，实测她卡在斜上 1 格的节点上出不来
                    //    （A* 放弃：在节点 -92,60,44 卡了 6 秒，我在 -91,59,43）。
                    //    只允许正交方向上下，路径会长一点但走得通。
                    if (diag && dy != 0) continue;
                    BlockPos nf = pos.offset(d[0], dy, d[1]);
                    if (closed.contains(nf)) continue;
                    if (!(allowDig ? standable(w, nf, true) : standableAir(w, nf, allowBridge))) continue;
                    // 斜走时，两个相邻直格至少要能站一个（防止贴角穿墙）
                    if (diag) {
                        BlockPos a = pos.offset(d[0], 0, 0);
                        BlockPos b = pos.offset(0, 0, d[1]);
                        boolean okA = allowDig ? standable(w, a, true) : standableAir(w, a);
                        boolean okB = allowDig ? standable(w, b, true) : standableAir(w, b);
                        if (!okA && !okB) continue;
                    }
                    double stepCost = (diag ? 14.1 : 10.0) + Math.abs(dy) * 3.0;
                    if (!allowDig) {
                        double hz = hazardCost(w, nf, allowBridge);
                        if (hz == Double.MAX_VALUE) continue;
                        stepCost += hz;
                    }
                    if (allowDig) {
                        for (BlockPos bb : toBreak(w, nf)) stepCost += digCost(idAt(w, bb));
                    }
                    double ng = g + stepCost;
                    if (ng < gScore.getOrDefault(nf, Double.MAX_VALUE)) {
                        gScore.put(nf, ng);
                        cameFrom.put(nf, pos);
                        byHash.put(nf.asLong(), nf);
                        double h = Math.sqrt(nf.distSqr(to)) * 10;
                        open.add(new long[]{nf.asLong(), (long) ((ng + h) * 100)});
                    }
                    break; // 这个方向只取第一个能站的
                }
                // ±1 都没有站台：按用户方案做 3×3 垂直探测找安全落点（中心列优先 + 缓存）
                FallProbe.Landing landing = safeLandingFor(w, pos, d, allowDig, allowBridge);
                if (landing != null && landing.damage() <= Math.max(0, fallDamageBudget)) {
                    BlockPos nf = new BlockPos(landing.x(), landing.landingY(), landing.z());
                    if (!closed.contains(nf)) {
                        double stepCost2 = (diag ? 14.1 : 10.0)
                                + landing.fallDistance() * 3.0
                                + landing.damage() * FALL_DAMAGE_WEIGHT;
                        if (!allowDig) {
                            double hz = hazardCost(w, nf, allowBridge);
                            if (hz != Double.MAX_VALUE) {
                                stepCost2 += hz;
                                double ng2 = g + stepCost2;
                                if (ng2 < gScore.getOrDefault(nf, Double.MAX_VALUE)) {
                                    gScore.put(nf, ng2);
                                    cameFrom.put(nf, pos);
                                    byHash.put(nf.asLong(), nf);
                                    double h = Math.sqrt(nf.distSqr(to)) * 10;
                                    open.add(new long[]{nf.asLong(), (long) ((ng2 + h) * 100)});
                                }
                            }
                        } else {
                            double ng2 = g + stepCost2;
                            if (ng2 < gScore.getOrDefault(nf, Double.MAX_VALUE)) {
                                gScore.put(nf, ng2);
                                cameFrom.put(nf, pos);
                                byHash.put(nf.asLong(), nf);
                                double h = Math.sqrt(nf.distSqr(to)) * 10;
                                open.add(new long[]{nf.asLong(), (long) ((ng2 + h) * 100)});
                            }
                        }
                    }
                }
            }
        }
        st.expanded += expanded;
        return Collections.emptyList();
    }

    private static List<BlockPos> buildPath(Map<BlockPos, BlockPos> cameFrom, BlockPos end) {
        List<BlockPos> path = new ArrayList<>();
        BlockPos cur = end;
        while (cur != null) {
            path.add(cur);
            cur = cameFrom.get(cur);
        }
        Collections.reverse(path);
        if (!path.isEmpty()) path.remove(0); // 去掉起点
        return path;
    }

    /** 把路径截成可读的一段（日志/调试用） */
    public static String describe(List<BlockPos> path, int n) {
        if (path.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < Math.min(n, path.size()); i++) {
            if (i > 0) sb.append(" → ");
            BlockPos p = path.get(i);
            sb.append(p.getX()).append(",").append(p.getY()).append(",").append(p.getZ());
        }
        if (path.size() > n) sb.append(" …共").append(path.size()).append("步");
        return sb.append("]").toString();
    }
}
