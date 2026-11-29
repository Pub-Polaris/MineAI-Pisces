package com.dshmc.brain;

import java.util.List;
import java.util.Map;

/**
 * 动机层（M0）：anchor / code / obsession。
 *
 * 🔴 设计底线（见 docs/THESIS.md §11.2）：
 *    动机项**不进效用求和**。它们只在反射之后、目标层之前做"改写/否决"，
 *    所以她会为不划算的东西吃亏 —— 那是特性，不是 bug。
 *
 * 本类**不许 import Minecraft 类**：这样 tools/test-brain.mjs 能单独编译它做单测。
 * 世界相关的东西（距离、是否有怪）由调用方算好，塞进 {@link Input}。
 */
public final class Motive {

    private Motive() {}

    /** 凭依对象：她对它有感情、不可交易、受威胁优先保护 */
    public record Anchor(String id, String kind, int x, int y, int z,
                         String entityUuid, String item,
                         long since, long lastSeen, long lostAt) {}

    /** 个人法典：她自己规定"不许做什么 / 必须做什么" */
    public record Code(String id, String kind, String goal, String condition, String note,
                       long since, int violations, long lastViolation) {}

    /** 荒谬的执念：不划算也要做完的自设目标 */
    public record Obsession(String id, String title, String goal, String metric,
                            long target, long progress, long adoptedAt, long lastProgressAt,
                            boolean done) {}

    /** 决策层需要的全部动机输入（死数据） */
    public record Input(double hp, double food, double anchorDist, boolean anchorThreatened,
                        boolean isNight, List<Anchor> anchors, List<Code> codes,
                        List<Obsession> obsessions, Map<String, Integer> inv,
                        double x, double z) {

        public static Input empty() {
            return new Input(20, 20, 999, false, false, List.of(), List.of(), List.of(),
                    Map.of(), 0, 0);
        }

        public boolean hasMotive() {
            return !anchors.isEmpty() || !codes.isEmpty() || !obsessions.isEmpty();
        }
    }

    /**
     * 动机层对决策的改写。
     *
     * @param x 目标坐标（可空；回家时带上 anchor 的位置，否则会用世界出生点，走错地方）
     * @param z 同上
     */
    public record Override(String rule, String goal, String reason, String ref,
                           Double x, Double z) {

        public static Override of(String rule, String goal, String reason, String ref) {
            return new Override(rule, goal, reason, ref, null, null);
        }
    }

    /** 执念进度 */
    public record Progress(long value, boolean done) {}

    /* ------------------------------------------------------------ 条件 --- */

    /** 法典条件：MVP 只有这三种，未知条件按"永远成立"处理 */
    private static boolean cond(String condition, Input in) {
        if (condition == null) return true;
        return switch (condition) {
            case "night" -> in.isNight();
            case "low_hp" -> in.hp() < 8;
            case "far_from_home" -> in.anchorDist() > 16;
            case "always" -> true;
            default -> true;
        };
    }

    private static Anchor homeAnchor(List<Anchor> anchors) {
        for (Anchor a : anchors) {
            if ("home".equals(a.kind())) return a;
        }
        return null;
    }

    /* ---------------------------------------------------------- 评估 --- */

    /**
     * 优先级：反射之后、目标层之前。
     * 顺序：保 anchor > 回家 > 法典要求 > 执念。
     *
     * @return null 表示动机层不干预
     */
    public static Override evaluate(Input in) {
        if (in == null || !in.hasMotive()) return null;

        Anchor home = homeAnchor(in.anchors);

        // 1) 凭依对象受威胁：让她去处理（打，还是跑由上层看血量决定）
        if (in.anchorThreatened() && in.hp() > 10) {
            String ref = home == null ? "anchor" : "anchor:" + home.id();
            return Override.of("anchor_defend", "survive", "凭依对象受威胁", ref);
        }

        // 2) 离家太远 + 夜里/血低 → 回家（硬约束，不是加权）
        //    🔴 必须带上 anchor 的坐标：如果只给 goal=return_home，执行层会走"世界出生点"，
        //       而家可能不在出生点 —— 实测 MCS 第一天语料里她整夜原地被骷髅射，
        //       因为出生点就是她站的位置，"回家"等于"不用走"。
        if (home != null && ((in.isNight() && in.anchorDist() > 16)
                || (in.hp() < 8 && in.anchorDist() > 8))) {
            return new Override("anchor_home", "return_home", "天黑了/快死了，得回家",
                    "anchor:" + home.id(), (double) home.x(), (double) home.z());
        }

        // 3) 法典要求（require）
        for (Code c : in.codes()) {
            if ("require".equals(c.kind()) && cond(c.condition(), in)) {
                return Override.of("code_require", c.goal(),
                        c.note() == null ? "自己定的规矩" : c.note(), "code:" + c.id());
            }
        }

        // 4) 荒谬的执念：没做完就一直做（不因失败/不划算而放弃）
        for (Obsession o : in.obsessions()) {
            if (o.done()) continue;
            Progress pr = progress(o, in);
            if (pr.value() < o.target()) {
                return Override.of("obsession", o.goal(), "执念：" + o.title(),
                        "obsession:" + o.id());
            }
        }
        return null;
    }

    /**
     * 法典否决：目标层选完之后调用。
     *
     * @return 需要加入 blocked 的 goal（即"不许选"），null 表示放行
     */
    public static String vetoGoal(Input in, String chosenGoal) {
        if (in == null || chosenGoal == null) return null;
        for (Code c : in.codes()) {
            if (!"forbid".equals(c.kind())) continue;
            if (!cond(c.condition(), in)) continue;
            if (chosenGoal.equals(c.goal())) return c.goal();
        }
        return null;
    }

    /* ---------------------------------------------------------- 进度 --- */

    /** 执念进度：inventory:<item> 或 distance:<x>,<z> */
    public static Progress progress(Obsession o, Input in) {
        if (o == null) return new Progress(0, false);
        String metric = o.metric() == null ? "" : o.metric();
        long value;
        if (metric.startsWith("inventory:")) {
            String item = metric.substring("inventory:".length());
            value = in.inv() == null ? 0 : in.inv().getOrDefault(item, 0);
        } else if (metric.startsWith("distance:")) {
            value = 0;
            String[] parts = metric.substring("distance:".length()).split(",");
            if (parts.length == 2) {
                try {
                    double ox = Double.parseDouble(parts[0].trim());
                    double oz = Double.parseDouble(parts[1].trim());
                    value = (long) Math.sqrt(Math.pow(in.x() - ox, 2) + Math.pow(in.z() - oz, 2));
                } catch (NumberFormatException ignored) {
                }
            }
        } else {
            value = 0;
        }
        return new Progress(value, value >= o.target());
    }

    /** 生成一个执念（id 由调用方给，避免依赖时间/随机以方便单测） */
    public static Obsession obsession(String id, String title, String goal, String metric,
                                      long target, long now) {
        return new Obsession(id, title, goal, metric, target, 0, now, now, false);
    }

    /** 推进执念（返回带新进度/完成标记的副本） */
    public static Obsession withProgress(Obsession o, Progress pr, long now) {
        return new Obsession(o.id(), o.title(), o.goal(), o.metric(), o.target(),
                pr.value(), o.adoptedAt(), now, pr.done());
    }
}
