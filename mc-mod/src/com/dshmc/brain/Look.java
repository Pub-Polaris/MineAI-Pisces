package com.dshmc.brain;

/**
 * 视线（yaw/pitch）与"跑"的小模型 —— 纯函数、无 Minecraft 依赖，可离线单测。
 *
 * 为什么单独写：真人走路时**不会**把视线焊死在行进方向上，也不会一直匀速前进。
 *   · 视线：大致朝前，但有小幅左右扫视 + 偶尔抬头/低头看（挖掘时看地、找树时看上方）；
 *   · 跑：路还长、地面平、血/饱食够才跑；贴脸、需要跳、背包负重时走。
 *
 * 参数先给保守默认值；用户用客户端录一段自己走路的 yaw/pitch（`dshmc.recordLook`），
 * `tools/look-stats.mjs` 会给出更接近真人的数值，再回来调这里。
 */
public final class Look {

    private Look() {}

    /** 角度归一化到 [-180, 180] */
    public static float wrap(float deg) {
        float d = deg % 360f;
        if (d > 180f) d -= 360f;
        if (d <= -180f) d += 360f;
        return d;
    }

    /** 朝目标角平滑靠近（每 tick 最多 maxStep 度，走最短弧） */
    public static float approach(float current, float target, float maxStep) {
        float diff = wrap(target - current);
        if (diff > maxStep) diff = maxStep;
        if (diff < -maxStep) diff = -maxStep;
        return wrap(current + diff);
    }

    /** 走路时的左右扫视偏移（±amp 度，周期约 6~10 秒） */
    public static float walkYawOffset(long tick, float phase, float amp) {
        double t = (tick + phase) / 20.0;           // 秒
        return (float) (Math.sin(t * 1.1) * amp + Math.sin(t * 0.37 + phase) * amp * 0.5);
    }

    /** 走路时的俯仰（略微看下前方地面，随时间慢变） */
    public static float walkPitch(long tick, float phase) {
        double t = (tick + phase) / 20.0;
        return (float) (8.0 + Math.sin(t * 0.8) * 8.0);
    }

    /**
     * 该不该跑。
     *
     * @param remaining  剩余路点（>8 才值得跑）
     * @param stepUp     下一步要跳/往上（跑着跳不稳，先不跑）
     * @param hp         血量
     * @param food       饱食度
     * @param enabled    配置开关
     */
    public static boolean shouldSprint(int remaining, boolean stepUp, double hp, int food,
                                       boolean enabled) {
        if (!enabled) return false;
        if (remaining < 8) return false;
        if (stepUp) return false;
        if (hp < 10) return false;
        if (food < 7) return false;
        return true;
    }
}
