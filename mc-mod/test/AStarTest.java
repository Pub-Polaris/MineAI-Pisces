package com.dshmc.bridge;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.core.BlockPos;

/**
 * A* 的离线单测 —— 不需要 Minecraft 客户端、不需要开服、不需要重启游戏。
 *
 * 为什么要有它：
 *   之前 A* 的每个 bug（目标高度错、分支爆炸、standable 太严）
 *   都只能「改代码 → 编译 → 装进 mods → 重启客户端 30 秒 → 看日志猜」。
 *   现在跑 `node tools/test-astar.mjs`，1 秒内验证。
 *
 * 跑法：node tools/test-astar.mjs
 */
public final class AStarTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        testFlatGroundPath();
        testFindFeetPicksAirNotDirt();
        testFindFeetReturnsNullOnSolidColumn();
        testWaterIsBlocking();
        testLeavesAreWalkable();
        testEmptyWorldReturnsEmpty();
        testUnreachableReturnsEmpty();
        testBudgetBounds();
        testLavaNeedsBridge();
        testDamageDetour();
        testFallSafeDrop();

        System.out.println();
        System.out.println("passed " + passed + " / failed " + failed);
        if (failed > 0) System.exit(1);
    }

    // ---------------------------------------------------------------- 测试用例 ---

    /** 平地 20 格：应该规划出非空路径，且终点接近目标 */
    private static void testFlatGroundPath() {
        FakeWorld w = new FakeWorld();
        w.ground(-20, 20, -20, 20); // y=0 是地面，上面是空气
        BlockPos from = new BlockPos(0, 1, 0);
        BlockPos to = new BlockPos(0, 1, 20);

        List<BlockPos> path = AStar.findPath(w, from, to, 64);

        check("flat 20 blocks -> path found", !path.isEmpty());
        if (!path.isEmpty()) {
            BlockPos end = path.get(path.size() - 1);
            double d = Math.sqrt(end.distSqr(to));
            check("end near target (dist " + fmt(d) + ")", d < 2.5);
            check("step count sane (" + path.size() + ")", path.size() >= 15 && path.size() <= 40);
        }
    }

    /**
     * findFeet 必须挑**空气**站位，不能挑泥土柱。
     *
     * 🔴 这就是线上真实踩过的 bug：standable 被放宽成"泥土也能挖开所以能站"，
     *    findFeet 于是返回一整根泥土柱当目标 → A* 永远认为终点不可达。
     */
    private static void testFindFeetPicksAirNotDirt() {
        FakeWorld w = new FakeWorld();
        // x=0,z=0 这一列：y<=60 全是泥土，y=61,62 是空气（可站立）
        for (int y = 0; y <= 60; y++) w.set(0, y, 0, "dirt");
        w.set(0, 61, 0, "air");
        w.set(0, 62, 0, "air");

        BlockPos feet = AStar.findFeet(w, 0, 0, 50); // 扫描范围 ±16

        check("findFeet returned a position", feet != null);
        if (feet != null) {
            check("findFeet picked y=61 (got " + feet.getY() + ")", feet.getY() == 61);
            check("ground below is solid", !"air".equals(w.idAt(0, feet.getY() - 1, 0)));
            check("body space is air", "air".equals(w.idAt(0, feet.getY(), 0)) && "air".equals(w.idAt(0, feet.getY() + 1, 0)));
        }
    }

    /** 整列全实心 → findFeet 必须返回 null，而不是硬塞一根泥土柱 */
    private static void testFindFeetReturnsNullOnSolidColumn() {
        FakeWorld w = new FakeWorld();
        for (int y = -20; y <= 40; y++) w.set(3, y, 3, "stone");

        BlockPos feet = AStar.findFeet(w, 3, 3, 10);
        check("solid column -> null", feet == null);
    }

    /** 水不能走 */
    private static void testWaterIsBlocking() {
        FakeWorld w = new FakeWorld();
        w.ground(-5, 5, -5, 5);
        for (int x = -5; x <= 5; x++)
            for (int z = -5; z <= 5; z++) {
                w.set(x, 1, z, "water");
                w.set(x, 2, z, "water");
            }
        check("water not standable", !AStar.standable(w, new BlockPos(0, 1, 0), true));
        check("water not standable (strict)", !AStar.standableStrict(w, new BlockPos(0, 1, 0)));
    }

    /** 树叶算可通行（要挖但能过） */
    private static void testLeavesAreWalkable() {
        FakeWorld w = new FakeWorld();
        w.ground(-5, 5, -5, 5);
        w.set(0, 1, 0, "oak_leaves");
        w.set(0, 2, 0, "oak_leaves");
        check("leaves standable", AStar.standable(w, new BlockPos(0, 1, 0), false));
        check("leaves need digging", !AStar.toBreak(w, new BlockPos(0, 1, 0)).isEmpty());
    }

    /** 空世界（脚下没东西）→ 找不到路 */
    private static void testEmptyWorldReturnsEmpty() {
        FakeWorld w = new FakeWorld();
        List<BlockPos> path = AStar.findPath(w, new BlockPos(0, 10, 0), new BlockPos(5, 10, 5), 64);
        check("floating world -> empty", path.isEmpty());
    }

    /** 目标太远（超出 maxDist）→ 返回空，不能死算 */
    private static void testUnreachableReturnsEmpty() {
        FakeWorld w = new FakeWorld();
        w.ground(-5, 5, -5, 5);
        List<BlockPos> path = AStar.findPath(w, new BlockPos(0, 1, 0), new BlockPos(0, 1, 500), 64);
        check("far target -> empty", path.isEmpty());
    }

    // ---------------------------------------------------------------- 工具 ---

    /**
     * 回归：不可达目标不能把服务端 tick 拖住。
     *
     * 实测事故：旧版固定 20000+80000 节点、无时间上限，单次寻路 570ms；
     * 决策机每 500ms 换一个目标再跑一次 → `Can't keep up! Running 2064ms or 41 ticks behind`，
     * 单人世界里这直接变成玩家「按键要按住一两秒」。
     */
    private static void testBudgetBounds() {
        // 一堵无限长的墙 + 地板，目标在墙后 → 只能耗尽预算
        AStar.Voxels w = (x, y, z) -> (y < 0 || (x == 4 && y <= 3)) ? "stone" : "air";
        long t0 = System.nanoTime();
        List<BlockPos> path = AStar.findAirPath(w, new BlockPos(0, 0, 0), new BlockPos(10, 0, 0), 32);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        AStar.Stats st = AStar.lastStats();
        check("unreachable wall -> empty", path.isEmpty());
        check("budget bounded (<80ms, got " + ms + "ms)", ms <= 80);
        check("stats recorded (nodes=" + st.expanded + ")", st.expanded > 0);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("  PASS  " + name);
        } else {
            failed++;
            System.out.println("  FAIL  " + name);
        }
    }

    /** 岩浆湖：默认不可通行（mob 的 malus -1 等价物） */
    private static void testLavaNeedsBridge() {
        FakeWorld w = new FakeWorld();
        w.ground(-20, 30, -20, 20);
        for (int x = 4; x <= 6; x++)
            for (int z = -20; z <= 20; z++) w.set(x, 0, z, "lava");
        List<BlockPos> noBridge = AStar.findAirPath(w, new BlockPos(0, 1, 0),
                new BlockPos(10, 1, 0), 64, 50, false);
        check("lava lake blocks path without bridge", noBridge.isEmpty());

        List<BlockPos> withBridge = AStar.findAirPath(w, new BlockPos(0, 1, 0),
                new BlockPos(10, 1, 0), 64, 50, true);
        check("lava lake crossable with bridge", !withBridge.isEmpty());
        boolean overLava = withBridge.stream().anyMatch(p -> p.getX() >= 4 && p.getX() <= 6);
        check("bridge path steps over lava", overLava);
    }

    /** 轻危险（岩浆块地面）应绕开，而不是直接踩过去 */
    private static void testDamageDetour() {
        FakeWorld w = new FakeWorld();
        w.ground(-20, 30, -20, 20);
        for (int x = 2; x <= 10; x++) w.set(x, 0, 0, "magma_block");
        List<BlockPos> path = AStar.findAirPath(w, new BlockPos(0, 1, 0),
                new BlockPos(14, 1, 0), 64, 50, false);
        check("damage strip: path found", !path.isEmpty());
        boolean detour = path.stream().anyMatch(p -> p.getZ() != 0);
        check("damage strip: path detours (z != 0)", detour);
    }

    /** 坠落伤害感知：预算不够时不走 6 格落差；预算够时允许安全掉落 */
    private static void testFallSafeDrop() {
        FakeWorld w = new FakeWorld();
        w.ground(-5, 15, -5, 5);                       // 地面 y=0
        for (int x = 0; x <= 3; x++) {
            for (int z = -3; z <= 3; z++) w.set(x, 6, z, "stone");  // y=6 高台
        }
        BlockPos from = new BlockPos(1, 7, 0);
        BlockPos to = new BlockPos(12, 1, 0);

        AStar.fallDamageBudget = 2;   // 不允许损失 >2 血：6 格落差伤害 3 → 不能走
        List<BlockPos> unsafe = AStar.findAirPath(w, from, to, 64, 50, false);
        check("fall-safe: 6-drop rejected with budget 2", unsafe.isEmpty());

        AStar.fallDamageBudget = 12;  // 允许：伤害 3 可接受
        List<BlockPos> safe = AStar.findAirPath(w, from, to, 64, 50, false);
        check("fall-safe: 6-drop allowed with budget 12", !safe.isEmpty());
        boolean dropped = safe.stream().anyMatch(p -> p.getY() < 6);
        check("fall-safe: path actually descends", dropped);
        AStar.fallDamageBudget = 12;
    }

    private static String fmt(double d) {
        return String.format("%.2f", d);
    }

    /** 假体素世界：map of "x,y,z" → 方块名，默认空气 */
    static final class FakeWorld implements AStar.Voxels {
        private final Map<String, String> blocks = new HashMap<>();

        void set(int x, int y, int z, String id) {
            blocks.put(key(x, y, z), id);
        }

        /** 在 y 平面铺一层石头地面（范围内） */
        void ground(int x0, int x1, int z0, int z1) {
            for (int x = x0; x <= x1; x++)
                for (int z = z0; z <= z1; z++) set(x, 0, z, "stone");
        }

        @Override
        public String idAt(int x, int y, int z) {
            return blocks.getOrDefault(key(x, y, z), "air");
        }

        private static String key(int x, int y, int z) {
            return x + "," + y + "," + z;
        }
    }
}
