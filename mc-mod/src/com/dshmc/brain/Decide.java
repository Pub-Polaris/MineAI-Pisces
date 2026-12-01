package com.dshmc.brain;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 分层决策器：组合 L0 反射 + M0 动机 + L1 目标。
 *
 * 流程：
 *   1. 反射层有否决权 → 立刻执行反射动作，目标挂起（不是取消）
 *   2. 动机层（anchor/code/obsession）可以**改写**目标（不进效用求和）
 *   3. 否则选目标 → 把目标翻译成动作
 *
 * 移植自 brain2/decide.mjs；动机层是 2026-11-29 新增。
 */
public final class Decide {

    /**
     * 决策结果。
     *
     * @param basis 这条决策的依据：rule / K1 / K2 / K3 / motive / random
     * @param ref   依据的引用（动机 id、知识条目 id 等），没有就 null
     */
    public record Decision(String kind, String rule, String goal, String reflex,
                           Action action, String reason, Map<String, Double> scores,
                           boolean switched, String basis, String ref) {}

    private Decide() {}

    /** 需要"出门跑一段"的高风险目标：夜里/虚弱时不该开始 */
    private static final Set<String> RISKY_GOALS = Set.of(
            "gather_wood", "gather_stone", "mine_iron", "dig_deeper", "hunt");

    /**
     * 风险启动门槛。
     *
     * v1 语料里最典型的"不像人"：夜里 20/20、空背包，照样出门砍树。
     * 规则：夜里 / hp<8 / food<8 时**不开始**长途任务，改成 吃 → 回家 → 待着。
     *
     * @return null = 放行；否则返回替代动作
     */
    public static Action riskGate(Feature w, String goal, Motive.Input motive) {
        if (w == null || goal == null || !RISKY_GOALS.contains(goal)) return null;
        boolean night = w.isNight();
        boolean weak = w.hp() < 8;
        boolean hungry = w.food() < 8;
        if (!night && !weak && !hungry) return null;

        // 饿/虚弱且身上有吃的 → 先吃
        if ((weak || hungry) && w.foodItems() > 0) return Action.eat();

        // 有 anchor 就用 anchor 当"家"；否则退回世界出生点
        if (motive != null) {
            for (Motive.Anchor a : motive.anchors()) {
                if (!"home".equals(a.kind())) continue;
                if (motive.anchorDist() > 8) {
                    return Action.gotoPos(a.x(), a.z(), "risk_home");
                }
                return Action.idle();
            }
        }
        if (w.baseDist() > 8) {
            return Action.gotoPos(w.baseX(), w.baseZ(), "risk_home");
        }
        return Action.idle();
    }

    /**
     * 目标 → 动作。
     *
     * ⚠️ 这是**规划器落地前的过渡映射**：每个目标直接对应一个动作。
     * 真正的 L2 计划驱动（"目标 → 多步计划 → 下一步"）还没接。
     */
    public static Action goalToAction(String goal, Feature f) {
        Feature w = f == null ? Feature.defaults() : f;
        switch (goal) {
            case "gather_wood": {
                // 每次只挖 1-2 个就重新决策：一个 2 分钟不抬头的动作既不像真人，
                // 也会错过中途的变化（遇到怪、发现矿、工具断了）。
                int count = Math.min(2, Math.max(1, 8 - w.logs()));
                return Action.gather("log", count);
            }
            case "gather_stone": {
                int count = Math.min(2, Math.max(1, 16 - w.cobble()));
                return Action.gather("stone", count);
            }
            case "mine_iron":
                // M1 P3：下矿状态机（找矿→挖→火把→回程），不再是挖一个算一个
                return Action.mine("iron_ore", 3);
            case "craft_table":
                return Action.craft("crafting_table", 1);
            case "craft_tools":
                // 已有木镐 + 够圆石 → 升级石镐；否则先做木镐。
                // 以前硬编码 wooden_pickaxe，所以她做出木镐后就永远卡在这一步。
                if (w.woodenPickaxe() > 0 && w.stonePickaxe() < 1 && w.cobble() >= 3) {
                    return Action.craft("stone_pickaxe", 1);
                }
                return Action.craft("wooden_pickaxe", 1);
            case "get_food":
                // 以前无条件 EAT —— 饿了但没吃的时会反复调 EAT 空转，
                // 而 HUNT 写好了却从来没有目标调用它。现在按有没有吃的分流。
                return w.foodItems() > 0 ? Action.eat() : Action.hunt();
            case "follow_player":
                return Action.followPlayer();
            case "survive": {
                // 反射层没接过（说明不是濒死），所以这是"还能处理"的生存问题。
                // 分情况，不要一律求援 —— 求援一次就是一次 LLM 调用。
                // 🔴 2026-12-01 审计：45 次死亡里不少是"半血还硬打"。血 <=12 且怪在 10 格内先撤。
                if (w.hostileDist() < 10 && w.hp() <= 12) return Action.flee("low_hp");
                if (w.hostileDist() < 6 && w.hp() > 12) return Action.attack();
                if (w.food() <= 10 && w.foodItems() > 0) return Action.eat();
                if (w.food() <= 10) return Action.escalate("no_food");
                // 🔴 以前这里无条件 return ATTACK：怪在 9.8 格（近战够不着）时也选打，
                //    每轮空挥、语料里 survive 的成功率只有 36%。没怪在近战距离内就别打。
                if (w.hostileDist() < 6) return Action.attack();
                return Action.idle();
            }
            case "shelter": {
                // 1) 离家太远 → 先回家  2) 玩家在附近 → 去他那儿  3) 原地待着
                if (w.baseDist() > 24) return Action.gotoPos(w.baseX(), w.baseZ(), "go_base");
                if (w.playerDist() < 24 && w.playerName() != null) return Action.followPlayer();
                return Action.idle();
            }
            case "smelt":
                return Action.smelt();
            case "craft_furnace":
                return Action.craft("furnace", 1);
            case "dig_deeper":
                return Action.gather("stone", 2);
            case "return_home":
                return Action.gotoPos(w.baseX(), w.baseZ(), "go_home");
            case "idle":
            default:
                // 🔴 闲着时**不要站着发呆**：四处走走，顺便可能发现新资源。
                return Action.wander();
        }
    }

    /** 分层决策（默认权重，无动机） */
    public static Decision decide(Feature f) {
        return decide(f, Goals.DEFAULT_WEIGHTS, null, 0.15, null, null);
    }

    /** 分层决策（无动机，兼容旧调用） */
    public static Decision decide(Feature f, Map<String, Map<String, Double>> weights,
                                  String currentGoal, double hysteresis, Set<String> blocked) {
        return decide(f, weights, currentGoal, hysteresis, blocked, null);
    }

    /**
     * 分层决策（带动机层）。
     *
     * @param blocked 正在退避的目标
     * @param motive  动机层输入（null = 没有动机，行为与以前完全一致）
     */
    public static Decision decide(Feature f, Map<String, Map<String, Double>> weights,
                                  String currentGoal, double hysteresis, Set<String> blocked,
                                  Motive.Input motive) {
        return decide(f, weights, currentGoal, hysteresis, blocked, motive,
                Long.MAX_VALUE, 0);
    }

    /**
     * @param goalAgeMs   当前目标已经坚持了多久（毫秒）
     * @param minCommitMs 目标承诺最短时间（A3；0 = 关闭）
     */
    public static Decision decide(Feature f, Map<String, Map<String, Double>> weights,
                                  String currentGoal, double hysteresis, Set<String> blocked,
                                  Motive.Input motive, long goalAgeMs, long minCommitMs) {
        return decide(f, weights, currentGoal, hysteresis, blocked, motive,
                goalAgeMs, minCommitMs, null);
    }

    /**
     * 带日程时段的完整决策：phase 只影响目标层权重（反射/动机不变）。
     * phase=null 时与旧版完全一致。
     */
    public static Decision decide(Feature f, Map<String, Map<String, Double>> weights,
                                  String currentGoal, double hysteresis, Set<String> blocked,
                                  Motive.Input motive, long goalAgeMs, long minCommitMs,
                                  Schedule.Phase phase) {
        Feature w = f == null ? Feature.defaults() : f;

        // 1) 反射层：保命优先，永远最高
        Reflex.Hit hit = Reflex.check(w);
        if (hit.veto()) {
            Action mapped = Action.fromReflex(hit.action());
            if ("IDLE".equals(mapped.type())) {
                return new Decision("idle", hit.name(), currentGoal == null ? "survive" : currentGoal,
                        hit.name(), null, null, null, false, "rule", null);
            }
            return new Decision("act", hit.name(), currentGoal == null ? "survive" : currentGoal,
                    hit.name(), mapped, hit.action().reason(), null, false, "rule", null);
        }

        // 2) 动机层：不进效用求和，直接改写目标（法典可以否决它；失败退避期间也要暂停）
        Set<String> effectiveBlocked = blocked;
        if (motive != null) {
            Motive.Override ov = Motive.evaluate(motive);
            if (ov != null) {
                // 🔴 动机也要吃失败退避：执念/锚点连续失败后，BrainRunner 会把它放进 BLOCKED。
                //    以前这里完全不看 blocked，于是"执念目标失败 415 次、每 500ms 重试一次"。
                boolean backedOff = blocked != null && blocked.contains(ov.goal());
                String veto = Motive.vetoGoal(motive, ov.goal());
                if (veto == null && !backedOff) {
                    // 动机改写可以带目标坐标（回家必须去 anchor，而不是世界出生点）
                    Action act = ov.x() != null && ov.z() != null
                            ? Action.gotoPos(ov.x(), ov.z(), ov.rule())
                            : goalToAction(ov.goal(), w);
                    String rule = "motive:" + ov.rule();
                    if ("IDLE".equals(act.type())) {
                        return new Decision("idle", rule, ov.goal(), null, null,
                                ov.reason(), null, false, "motive", ov.ref());
                    }
                    if ("ESCALATE".equals(act.type())) {
                        return new Decision("escalate", rule, ov.goal(), null, null,
                                act.reason(), null, false, "motive", ov.ref());
                    }
                    return new Decision("act", rule, ov.goal(), null, act,
                            ov.reason(), null, false, "motive", ov.ref());
                }
                if (veto != null) {
                    // 法典把自己的动机也挡了（不许做）：把它加进屏蔽，继续走目标层
                    effectiveBlocked = new LinkedHashSet<>(
                            blocked == null ? Set.of() : blocked);
                    effectiveBlocked.add(veto);
                }
                // backedOff：动机暂时暂停，继续走目标层（目标层同样会跳过被屏蔽的目标）
            }
        }

        // 3) 目标层：效用最大者
        Goals.Choice picked = Goals.chooseGoal(w.toGoalsFeat(), weights, currentGoal,
                hysteresis, effectiveBlocked, phase);
        String note = null;

        // 3b) 法典否决目标层选择 → 屏蔽后重选一次
        String veto = Motive.vetoGoal(motive, picked.goal());
        if (veto != null) {
            Set<String> b2 = new LinkedHashSet<>(effectiveBlocked == null ? Set.of() : effectiveBlocked);
            b2.add(veto);
            picked = Goals.chooseGoal(w.toGoalsFeat(), weights, currentGoal, hysteresis, b2, phase);
            note = "code_veto:" + veto;
        }

        // 3b2) 目标承诺（A3）：刚选的目标至少坚持 minCommitMs，避免每次 500ms 换目标
        boolean committed = false;
        if (currentGoal != null && minCommitMs > 0 && goalAgeMs < minCommitMs
                && !picked.goal().equals(currentGoal)
                && (effectiveBlocked == null || !effectiveBlocked.contains(currentGoal))
                && Motive.vetoGoal(motive, currentGoal) == null) {
            committed = true;
        }
        String goalNow = committed ? currentGoal : picked.goal();

        // 3c) 风险启动门槛：夜里 / 低血 / 饿的时候，不要开始长途采集与探险
        Action risk = riskGate(w, goalNow, motive);
        if (risk != null) {
            String gateRule = "risk_gate:" + goalNow;
            if ("IDLE".equals(risk.type())) {
                return new Decision("idle", gateRule, "shelter", null, null,
                        "夜里/虚弱，先躲着", picked.scores(), picked.switched(), "rule", null);
            }
            return new Decision("act", gateRule, goalNow, null, risk,
                    "risk_gate", picked.scores(), picked.switched(), "rule", null);
        }

        Action action = goalToAction(goalNow, w);
        String rule = (committed ? "commit:" : "goal:") + goalNow;

        if ("IDLE".equals(action.type())) {
            return new Decision("idle", rule, goalNow, null, null, note,
                    picked.scores(), picked.switched(), "rule", null);
        }
        if ("ESCALATE".equals(action.type())) {
            return new Decision("escalate", rule, goalNow, null, null,
                    note == null ? action.reason() : note, picked.scores(), picked.switched(),
                    "rule", null);
        }
        return new Decision("act", rule, goalNow, null, action, note,
                picked.scores(), picked.switched(), "rule", null);
    }
}
