package com.dshmc.brain;

/**
 * 夜间安全 + 远距离返航的**纯判据**（无 Minecraft 依赖，可离线单测）。
 *
 * 背景（2026-12-02 审计 #2）：2 小时死 8 次，其中 Phantom 3 次，且幻翼是在
 * 开阔地被俯冲打死的；另外 return_home 一次性对家跑 60+ 格 A*，2 小时 122 次
 * no-path。策略改动放在这里做判据、在 BrainRunner / server.NightShelter 落地：
 *
 *   1) 夜里先看床；没床就按"最小掩体"处理（有顶区域 → 挖土坡壁龛 → 4 格临时掩体），
 *      **不盖完整房子**（用户 2026-12-02 口径：真人不会自己盖要塞）。
 *   2) 连续死亡（120s 内 ≥2 次）后，夜里不再回原来的开阔点，优先掩体。
 *   3) 离家/目标超过 {@link #SAFE_LEG} 格时拆成小段走，失败按角度换落点，
 *      不再整段 A* 硬搜。
 *
 * 判据的输入全是原始值（dayTime/距离/血量/是否见天/是否有怪），
 * 这样测试不需要起服务端，e2e 之外也能回归。
 */
public final class NightSafety {

    /** dayTime 夜间区间 [13000, 23000)，与 Schedule.NIGHT 一致。 */
    public static final long NIGHT_START = 13000L;
    public static final long NIGHT_END = 23000L;

    /** 单段返航最大水平距离（格）。24 格 A* 在 20~25ms 预算内基本搜得完。 */
    public static final int SAFE_LEG = 24;

    /** 连续死亡判定窗口（ms）。 */
    public static final long DEATH_WINDOW_MS = 120_000L;

    /** 敌对生物多近就不算"能安心躲"：先交给反射层打/逃。 */
    public static final double HOSTILE_SAFE_DIST = 8.0;

    /** 血/饱食低于这个值不"蹲着不动"：先吃/先保命。 */
    public static final double HOLD_MIN_HP = 12.0;
    public static final double HOLD_MIN_FOOD = 12.0;

    /** 临时掩体的方块总数：3 格墙 + 1 格顶（不是房子）。 */
    public static final int COVER_BLOCKS = 4;

    /** 夜间最小掩体的方案。 */
    public enum Plan {
        /** 白天/不该动：交给正常决策。 */
        NONE,
        /** 有床（或已在睡）：交给 maintenance:sleep。 */
        SLEEP,
        /** 已经在有顶处：原地待着，别在夜里回开阔地。 */
        HOLD,
        /** 头顶见天：先找附近现成有顶位置。 */
        SEARCH_COVER,
        /** 附近没现成掩体：往实心坡里挖 1×2 壁龛。 */
        DIG_IN,
        /** 不能挖（平地）：用 4 格方块搭最小掩体。 */
        BUILD_COVER
    }

    private NightSafety() {}

    /** dayTime 是否夜里（floorMod 兼容负数；只认 dayTime，不认 Level.isNight —— flat 世界的坑）。 */
    public static boolean isNight(long dayTime) {
        long t = Math.floorMod(dayTime, 24000L);
        return t >= NIGHT_START && t < NIGHT_END;
    }

    /**
     * 夜间该做什么。
     *
     * @param night      是否夜里（dayTime 判）
     * @param sleeping   正在睡觉
     * @param hasBed     附近有床（64 格内记忆/24 格扫描）
     * @param covered    头顶有顶（看不到天：树冠/建筑/山体/自己挖的壁龛）
     * @param exposed    头顶见天（开阔地）
     * @param deathLoop  120s 内连续死亡 ≥2 次
     * @param hostileDist 最近敌对生物距离（格，没有就 99）
     */
    public static Plan plan(boolean night, boolean sleeping, boolean hasBed, boolean covered,
                            boolean exposed, boolean deathLoop, double hostileDist,
                            double hp, double food) {
        if (!night) return Plan.NONE;
        if (sleeping) return Plan.SLEEP;
        // 濒死/饥饿/近怪：让反射层和生存目标先处理，别蹲下来送死
        if (hp < 6) return Plan.NONE;
        if (hostileDist < HOSTILE_SAFE_DIST) return Plan.NONE;
        if (hasBed) return Plan.SLEEP;
        if (covered) {
            // 有顶：没床就待着（连续死亡后更要待着，绝不回开阔地）
            if (hp < HOLD_MIN_HP || food < HOLD_MIN_FOOD) return Plan.NONE; // 先吃/回血
            return Plan.HOLD;
        }
        if (exposed) return Plan.SEARCH_COVER;
        // covered/exposed 都 false：状态未知（比如刚传送），保守当成见天
        return Plan.SEARCH_COVER;
    }

    /** 找不到现成有顶位置后的兜底：先挖坡（零材料），再搭 4 格掩体。 */
    public static Plan fallback(boolean canDig, boolean hasBlocks) {
        if (canDig) return Plan.DIG_IN;
        if (hasBlocks) return Plan.BUILD_COVER;
        return Plan.NONE;
    }

    /** 120s 内连续死亡（重生/夜间策略共用同一判据）。 */
    public static boolean deathLoop(long now, long lastDeathAt, int streak) {
        return streak >= 2 && lastDeathAt > 0 && now - lastDeathAt <= DEATH_WINDOW_MS;
    }

    /**
     * 4 格临时掩体相对玩家脚部的偏移（{dx,dy,dz}）：
     * 前 3 个是贴墙的柱（脚/头/顶），第 4 个是玩家头顶的顶盖。
     *
     * @param dir 0=东 1=南 2=西 3=北（墙在玩家哪一侧）
     */
    public static int[][] coverOffsets(int dir) {
        int dx = switch (Math.floorMod(dir, 4)) {
            case 0 -> 1;
            case 2 -> -1;
            default -> 0;
        };
        int dz = switch (Math.floorMod(dir, 4)) {
            case 1 -> 1;
            case 3 -> -1;
            default -> 0;
        };
        return new int[][]{
                {dx, 0, dz},   // 墙脚
                {dx, 1, dz},   // 墙头
                {dx, 2, dz},   // 墙顶（给顶盖当支撑）
                {0, 2, 0}      // 玩家头顶的顶盖
        };
    }

    /**
     * 返航落点（纯函数）：目标比一段远时只走到一段之内，失败时换角度绕。
     *
     * @param fails 连续失败次数（0=直走；每 +1 换 ±50°/±95°/140°）
     * @return {x,z}；距离 ≤ maxLeg 时直接返回目标
     */
    public static int[] legTarget(int px, int pz, int gx, int gz, int maxLeg, int fails) {
        double dx = gx - px;
        double dz = gz - pz;
        double dist = Math.hypot(dx, dz);
        if (dist <= maxLeg) return new int[]{gx, gz};
        double ang = Math.atan2(dz, dx) + detourAngle(fails);
        return new int[]{
                px + (int) Math.round(Math.cos(ang) * maxLeg),
                pz + (int) Math.round(Math.sin(ang) * maxLeg)
        };
    }

    /** 第 fails 次失败时的偏航角（弧度）：0 直走，然后左右交替、越来越大。 */
    public static double detourAngle(int fails) {
        return switch (Math.floorMod(fails, 6)) {
            case 0 -> 0.0;
            case 1 -> Math.toRadians(50);
            case 2 -> Math.toRadians(-50);
            case 3 -> Math.toRadians(95);
            case 4 -> Math.toRadians(-95);
            default -> Math.toRadians(140);
        };
    }
}
