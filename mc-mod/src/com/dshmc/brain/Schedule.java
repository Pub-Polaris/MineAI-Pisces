package com.dshmc.brain;

import java.util.Set;

/**
 * T1 日程层：把游戏时间映射成"时辰"，每个时辰给一个偏好目标。
 *
 * 纯函数，不碰 Minecraft 类，便于离线单测；BrainRunner 只负责把
 * {@code level.getDayTime()} 等世界状态喂进来。
 *
 * 时辰分档（tick 取 dayTime % 24000）：
 * <pre>
 *   DAWN     [23000, 24000) ∪ [0, 1000)   回家/吃
 *   MORNING  [1000, 5000)                 农活/采集
 *   DAY      [5000, 9000)                 下矿/探索
 *   EVENING  [9000, 13000)                回家存箱（12000-13000 也算傍晚）
 *   NIGHT    [13000, 23000)               睡觉/避难
 * </pre>
 *
 * 权重倍率只做"时段偏好"，不做效用求和：偏好目标 ×1.25，
 * 夜里禁止的户外目标 ×0.5，其余 ×1.0。
 */
public final class Schedule {

    /** 原版一天 24000 tick。 */
    public static final long DAY_LENGTH = 24000L;

    /** 一天的时辰。 */
    public enum Phase {
        DAWN,
        MORNING,
        DAY,
        EVENING,
        NIGHT
    }

    /** 时辰对应的目标槽位。 */
    public record Slot(Phase phase, String preferredGoal, String note) {}

    /** 偏好目标倍率。 */
    public static final double PREFERRED_MULT = 1.25;
    /** 夜间禁止目标倍率。 */
    public static final double FORBIDDEN_MULT = 0.5;
    /** 其余目标倍率。 */
    public static final double NEUTRAL_MULT = 1.0;

    /** 夜里不该在户外做的目标。 */
    public static final Set<String> NIGHT_FORBIDDEN = Set.of("mine_iron", "explore");

    /** 户外安全要求最近的敌对生物至少这么远（格）。 */
    public static final double HOSTILE_SAFE_DIST = 10.0;

    private Schedule() {}

    /**
     * dayTime -> 时辰。负数也做环形归一（floorMod），不会落到未定义区间。
     */
    public static Phase phaseOf(long dayTime) {
        long t = Math.floorMod(dayTime, DAY_LENGTH);
        if (t >= 23000 || t < 1000) return Phase.DAWN;
        if (t < 5000) return Phase.MORNING;
        if (t < 9000) return Phase.DAY;
        if (t < 13000) return Phase.EVENING;
        return Phase.NIGHT;
    }

    /**
     * 每个时辰的偏好目标与一句备注（备注只给人看/日志用，不参与决策）。
     */
    public static Slot slotFor(Phase phase) {
        return switch (phase) {
            case DAWN -> new Slot(phase, "return_home", "回家/吃");
            case MORNING -> new Slot(phase, "gather_wood", "农活/采集");
            case DAY -> new Slot(phase, "mine_iron", "下矿/探索");
            case EVENING -> new Slot(phase, "store_items", "回家存箱");
            case NIGHT -> new Slot(phase, "sleep", "睡觉/避难");
        };
    }

    /**
     * 目标在当前时辰的权重倍率：偏好 1.25，夜里禁止目标 0.5，其余 1.0。
     * goal 为 null 时按"其余"处理，方便 Decide 里 current 可能为空的情况。
     */
    public static double weightMultiplier(Phase phase, String goal) {
        if (goal == null) return NEUTRAL_MULT;
        if (phase == Phase.NIGHT && NIGHT_FORBIDDEN.contains(goal)) return FORBIDDEN_MULT;
        if (phase != null && slotFor(phase).preferredGoal().equals(goal)) return PREFERRED_MULT;
        return NEUTRAL_MULT;
    }

    /**
     * 当前时辰能不能在户外待着：夜里，或者最近的敌对生物 &lt; 10 格，都不安全。
     *
     * @param phase       当前时辰
     * @param isNight     世界是不是真的在夜里（服务端 isDay() 的反面）
     * @param hostileDist 最近的敌对生物距离（格）；没有怪时传很大的数
     */
    public static boolean outdoorSafe(Phase phase, boolean isNight, double hostileDist) {
        if (isNight || phase == Phase.NIGHT) return false;
        return hostileDist >= HOSTILE_SAFE_DIST;
    }

    /** 时辰的调试名字（日志/语料用）。 */
    public static String name(Phase phase) {
        return phase == null ? "unknown" : phase.name().toLowerCase(java.util.Locale.ROOT);
    }
}
