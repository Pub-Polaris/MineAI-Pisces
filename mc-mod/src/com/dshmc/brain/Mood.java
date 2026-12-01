package com.dshmc.brain;

/**
 * 情绪状态（2026-12-02）。
 *
 * 只做"可观察 + 轻量影响"，不覆盖生存反射。三条轴：
 *   scared（刚被打了/快死） / happy（玩家在旁边、挖到东西） / lonely（太久没见到人）
 * 每次决策衰减一点，取最高分作为 current()。
 */
public final class Mood {

    private Mood() {}

    private static float scared = 0f;
    private static float happy = 0f;
    private static float lonely = 0f;

    public static void reset() {
        scared = 0f;
        happy = 0f;
        lonely = 0f;
    }

    public static void onHurt() {
        scared = clamp(scared + 0.35f);
    }

    public static void onDeath() {
        scared = 1f;
        lonely = clamp(lonely + 0.2f);
    }

    public static void onPlayerNear() {
        happy = clamp(happy + 0.20f);
        lonely = clamp(lonely - 0.30f);
    }

    public static void onPlayerFar(long msSinceSeen) {
        if (msSinceSeen > 5 * 60_000L) lonely = clamp(lonely + 0.05f);
    }

    public static void onFoundSomething() {
        happy = clamp(happy + 0.20f);
    }

    /** 每次决策衰减；scared 衰减快一点（受惊会平复） */
    public static void decay() {
        scared = clamp(scared * 0.985f);
        happy = clamp(happy * 0.995f);
        lonely = clamp(lonely * 0.998f);
    }

    public static float scared() { return scared; }
    public static float happy() { return happy; }
    public static float lonely() { return lonely; }

    /** 当前主导情绪（用于说话/命令） */
    public static String current() {
        float max = Math.max(scared, Math.max(happy, lonely));
        if (max < 0.15f) return "平静";
        if (max == scared) return "害怕";
        if (max == happy) return "开心";
        return "孤单";
    }

    public static String describe() {
        return current() + String.format("（怕=%.2f 开心=%.2f 孤单=%.2f）", scared, happy, lonely);
    }

    private static float clamp(float v) {
        if (v < 0f) return 0f;
        return Math.min(1f, v);
    }
}
