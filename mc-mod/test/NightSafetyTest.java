import com.dshmc.brain.NightSafety;

/**
 * NightSafety（夜间防幻翼 + 远距离返航分段）纯判据单测。
 *
 * 不依赖 Minecraft / 服务端；`node tools/test-brain.mjs` 只要把本文件加进
 * sources + mains 就能跑（见任务 T1 报告：共享脚本由 Lead 接线）。
 */
public final class NightSafetyTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        // ---------- 1) 夜间判定边界（只认 dayTime；负数 floorMod） ----------
        t("13000 是夜里", NightSafety.isNight(13000));
        t("18000 是夜里", NightSafety.isNight(18000));
        t("22999 仍是夜里", NightSafety.isNight(22999));
        t("23000 不是夜里", !NightSafety.isNight(23000));
        t("6000 不是夜里", !NightSafety.isNight(6000));
        t("0 不是夜里", !NightSafety.isNight(0));
        t("24000 回绕=0 不是夜里", !NightSafety.isNight(24000));
        t("-1000 回绕=23000 不是夜里", !NightSafety.isNight(-1000));
        t("-5000 回绕=19000 是夜里", NightSafety.isNight(-5000));

        // ---------- 2) 夜间方案矩阵 ----------
        t("白天 -> NONE",
                NightSafety.plan(false, false, false, false, true, false, 99, 20, 20)
                        == NightSafety.Plan.NONE);
        t("夜里正睡着 -> SLEEP",
                NightSafety.plan(true, true, false, false, true, false, 99, 20, 20)
                        == NightSafety.Plan.SLEEP);
        t("夜里有床 -> 交给睡觉维护 SLEEP",
                NightSafety.plan(true, false, true, false, true, false, 99, 20, 20)
                        == NightSafety.Plan.SLEEP);
        t("夜里有顶 -> 原地待着 HOLD",
                NightSafety.plan(true, false, false, true, false, false, 99, 20, 20)
                        == NightSafety.Plan.HOLD);
        t("夜里见天 -> 找掩体 SEARCH_COVER",
                NightSafety.plan(true, false, false, false, true, false, 99, 20, 20)
                        == NightSafety.Plan.SEARCH_COVER);
        t("状态未知（covered/exposed 都 false）保守当见天",
                NightSafety.plan(true, false, false, false, false, false, 99, 20, 20)
                        == NightSafety.Plan.SEARCH_COVER);
        t("怪在 7 格内 -> 不蹲，交给反射 NONE",
                NightSafety.plan(true, false, false, false, true, false, 7, 20, 20)
                        == NightSafety.Plan.NONE);
        t("怪在 8 格（阈值）-> 仍找掩体",
                NightSafety.plan(true, false, false, false, true, false, 8, 20, 20)
                        == NightSafety.Plan.SEARCH_COVER);
        t("濒死 hp=5 -> NONE（先保命）",
                NightSafety.plan(true, false, false, false, true, false, 99, 5, 20)
                        == NightSafety.Plan.NONE);
        t("有顶但饿 food=8 -> NONE（先吃）",
                NightSafety.plan(true, false, false, true, false, false, 99, 20, 8)
                        == NightSafety.Plan.NONE);
        t("有顶且连续死亡 -> 仍然 HOLD（不回开阔地）",
                NightSafety.plan(true, false, false, true, false, true, 99, 20, 20)
                        == NightSafety.Plan.HOLD);
        t("见天且连续死亡 -> 照样找掩体",
                NightSafety.plan(true, false, false, false, true, true, 99, 20, 20)
                        == NightSafety.Plan.SEARCH_COVER);

        // ---------- 3) 兜底：先挖坡，再搭掩体，都没有就交给正常决策 ----------
        t("能挖 -> DIG_IN", NightSafety.fallback(true, true) == NightSafety.Plan.DIG_IN);
        t("不能挖但有方块 -> BUILD_COVER",
                NightSafety.fallback(false, true) == NightSafety.Plan.BUILD_COVER);
        t("都不能 -> NONE", NightSafety.fallback(false, false) == NightSafety.Plan.NONE);

        // ---------- 4) 连续死亡判定 ----------
        long now = 1_000_000L;
        t("120s 内第 2 次死亡 -> 死亡循环",
                NightSafety.deathLoop(now, now - 119_000, 2));
        t("120s 内第 3 次死亡 -> 死亡循环",
                NightSafety.deathLoop(now, now - 1_000, 3));
        t("只有 1 次 -> 不算循环", !NightSafety.deathLoop(now, now - 1_000, 1));
        t("超过 120s -> 不算循环", !NightSafety.deathLoop(now, now - 121_000, 2));
        t("没有死亡记录 -> 不算循环", !NightSafety.deathLoop(now, 0, 2));

        // ---------- 5) 4 格临时掩体几何（不是盖房子） ----------
        for (int dir = 0; dir < 4; dir++) {
            int[][] off = NightSafety.coverOffsets(dir);
            boolean size = off.length == NightSafety.COVER_BLOCKS;
            boolean wall = off[0][0] == off[1][0] && off[1][0] == off[2][0]
                    && off[0][2] == off[1][2] && off[1][2] == off[2][2];
            boolean heights = off[0][1] == 0 && off[1][1] == 1 && off[2][1] == 2;
            boolean roofOverHead = off[3][0] == 0 && off[3][2] == 0 && off[3][1] == 2;
            boolean adjacentWall = Math.abs(off[2][0]) + Math.abs(off[2][2]) == 1;
            t("掩体 dir=" + dir + " 4 格/墙竖直/顶盖在头顶",
                    size && wall && heights && roofOverHead && adjacentWall);
        }
        int[][] east = NightSafety.coverOffsets(0);
        t("dir=0 墙在东侧", east[0][0] == 1 && east[0][2] == 0);
        int[][] south = NightSafety.coverOffsets(1);
        t("dir=1 墙在南侧", south[0][0] == 0 && south[0][2] == 1);
        t("dir=-1 等价 dir=3（floorMod）",
                NightSafety.coverOffsets(-1)[0][2] == NightSafety.coverOffsets(3)[0][2]);

        // ---------- 6) 返航分段 ----------
        // 短目标：直接返回目标（不拆）
        int[] near = NightSafety.legTarget(0, 0, 10, 0, NightSafety.SAFE_LEG, 0);
        t("10 格目标不拆段", near[0] == 10 && near[1] == 0);

        // 长目标：落点在 24 格附近，且朝目标方向
        int[] far0 = NightSafety.legTarget(0, 0, 100, 0, NightSafety.SAFE_LEG, 0);
        double far0Len = Math.hypot(far0[0], far0[1]);
        t("100 格目标第一段长度 ≈24", far0Len >= 23 && far0Len <= 25);
        t("100 格目标第一段朝正东", Math.abs(far0[1]) <= 1);
        t("分段落点不超过单段长度",
                Math.hypot(far0[0], far0[1]) <= NightSafety.SAFE_LEG + 1);

        // 斜目标也应落在半径 24 的圆上
        int[] farDiag = NightSafety.legTarget(-5, 7, 95, -107, NightSafety.SAFE_LEG, 0);
        double diagLen = Math.hypot(farDiag[0] + 5, farDiag[1] - 7);
        t("斜向目标第一段长度 ≈24", diagLen >= 23 && diagLen <= 25);

        // 失败后换角度：不再正东，且绕开同一面墙
        int[] far1 = NightSafety.legTarget(0, 0, 100, 0, NightSafety.SAFE_LEG, 1);
        t("第 1 次失败换角度（有 z 分量）", Math.abs(far1[1]) >= 8);
        t("换角度后仍是一段", Math.hypot(far1[0], far1[1]) <= NightSafety.SAFE_LEG + 1);
        int[] far2 = NightSafety.legTarget(0, 0, 100, 0, NightSafety.SAFE_LEG, 2);
        t("第 2 次失败换到另一侧", far1[1] * far2[1] < 0);

        // 失败角度循环：0 直走、然后左右交替、最大约 140°
        t("fails=0 直走角度为 0", NightSafety.detourAngle(0) == 0.0);
        t("fails=1 偏航 > 0", NightSafety.detourAngle(1) > 0);
        t("fails=2 偏航 < 0", NightSafety.detourAngle(2) < 0);
        t("fails=3 更大偏航", Math.abs(NightSafety.detourAngle(3))
                > Math.abs(NightSafety.detourAngle(1)));
        t("fails 循环回 0", NightSafety.detourAngle(6) == 0.0);
        t("fails 负数也不炸", NightSafety.detourAngle(-1) == NightSafety.detourAngle(5));

        // 已经进入单段距离：不拆，直接给目标（避免在门口绕圈）
        int[] close = NightSafety.legTarget(0, 0, 20, 0, NightSafety.SAFE_LEG, 4);
        t("≤24 格目标不拆段（即使有失败计数）", close[0] == 20 && close[1] == 0);

        // 自定义单段长度（自检/参数化）
        int[] custom = NightSafety.legTarget(0, 0, 100, 0, 8, 0);
        double customLen = Math.hypot(custom[0], custom[1]);
        t("maxLeg=8 时落点长度 ≈8", customLen >= 7 && customLen <= 9);

        System.out.println("\n  NightSafety: " + pass + " passed / " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static void t(String name, boolean cond) {
        if (cond) pass++;
        else {
            fail++;
            System.out.println("    FAIL " + name);
        }
    }
}
