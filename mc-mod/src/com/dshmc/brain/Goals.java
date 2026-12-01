package com.dshmc.brain;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * L1 目标选择层：效用评分 Σw·x。
 *
 * 移植自 brain2/goals.mjs。逻辑逐条照搬，**尤其是两条设计教训**：
 *
 * ① 前置条件必须**乘进需求**里，不能独立加分。
 *    反例：石头够了（stoneDeficit=0）但 haveWood/safeToAct 作为独立特征仍然白送分
 *    → 「资源都够了还在挖石头」。
 *
 * ② 滞后奖励只给效用本来就 > 0 的目标。
 *    否则已经有工作台了，"想做工作台"这个 0 分目标会被抬到 0.15 压过 idle 的 0.05，
 *    实测 10 分钟里选了 265 次 craft_table。
 */
public final class Goals {

    /** 目标列表（顺序固定：并列时取第一个，保证确定性） */
    public static final List<String> GOALS = List.of(
            "survive",
            "gather_wood",
            "craft_table",
            "craft_tools",
            "gather_stone",
            "mine_iron",
            "get_food",
            "shelter",
            "follow_player",
            "smelt",
            "craft_furnace",
            "dig_deeper",
            "return_home",
            "idle");

    /** 每个目标用哪些特征（顺序固定，权重向量按这个顺序存） */
    public static final Map<String, List<String>> GOAL_FEATURES = new LinkedHashMap<>();

    /** 初始权重（从旧 9 条规则的优先级反推，之后由数据学习覆盖） */
    public static final Map<String, Map<String, Double>> DEFAULT_WEIGHTS = new LinkedHashMap<>();

    static {
        feat("survive", "hpDeficit", "foodDeficit", "hostileNear");
        feat("gather_wood", "wantWood");
        feat("craft_table", "wantTable");
        feat("craft_tools", "wantTools");
        feat("gather_stone", "wantStone");
        feat("mine_iron", "wantIron");
        feat("get_food", "wantFood");
        feat("shelter", "wantShelter");
        feat("follow_player", "playerNear");
        feat("smelt", "wantSmelt");
        feat("craft_furnace", "wantFurnace");
        feat("dig_deeper", "wantDig");
        feat("return_home", "wantHome");
        feat("idle", "bias");

        weight("survive", "hpDeficit", 3.0, "foodDeficit", 2.5, "hostileNear", 2.5);
        weight("gather_wood", "wantWood", 1.8);
        weight("craft_table", "wantTable", 1.2);
        weight("craft_tools", "wantTools", 1.6);
        weight("gather_stone", "wantStone", 1.0);
        weight("mine_iron", "wantIron", 1.15);
        weight("get_food", "wantFood", 1.4);
        weight("shelter", "wantShelter", 2.1);
        weight("follow_player", "playerNear", 0.5);
        weight("smelt", "wantSmelt", 1.3);
        weight("craft_furnace", "wantFurnace", 1.0);
        weight("dig_deeper", "wantDig", 1.1);
        weight("return_home", "wantHome", 2.4);
        weight("idle", "bias", 0.05);
    }

    private static void feat(String g, String... keys) {
        GOAL_FEATURES.put(g, List.of(keys));
    }

    /** 语法糖：weight(goal, k1,v1, k2,v2, ...) */
    private static void weight(String g, Object... kv) {
        Map<String, Double> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), ((Number) kv[i + 1]).doubleValue());
        }
        DEFAULT_WEIGHTS.put(g, m);
    }

    private Goals() {}

    /* -------------------------------------------------------- 世界特征 --- */

    /**
     * 输入特征（不可变）。字段和 JS 版一致，缺省的用默认值填。
     * 这样服务端从世界读出来之后直接构造，不必过 JSON。
     */
    public record Feat(
            double hp, double food,
            int logs, int cobble, int foodItems,
            double hostileDist, double playerDist,
            boolean isNight, double light,
            int table, int furnace, int pickaxe, int woodenPickaxe, int stonePickaxe,
            double toolWorstPercent,
            int planks, int sticks, int coal, int charcoal, int ironIngot,
            double baseDist, double y,
            double idleSecs,
            Map<String, Integer> failed) {

        public static Feat defaults() {
            return new Feat(20, 20, 0, 0, 0, 999, 999, false, -1,
                    0, 0, 0, 0, 0, -1, 0, 0, 0, 0, 0, 0, 70, 0, Map.of());
        }
    }

    /* ------------------------------------------------------ 特征向量 --- */

    /** chooseGoal 的结果 */
    public record Choice(String goal, Map<String, Double> scores,
                         Map<String, Map<String, Double>> features, boolean switched) {}

    /** 把世界特征映射成每个目标的 [0,1] 特征向量。纯函数。 */
    public static Map<String, Map<String, Double>> goalFeatureVector(Feat f) {
        Feat w = f == null ? Feat.defaults() : f;

        double hp = w.hp();
        double food = w.food();
        double logs = w.logs();
        double cobble = w.cobble();
        double foodItems = w.foodItems();
        double hostileDist = w.hostileDist();
        double playerDist = w.playerDist();
        boolean isNight = w.isNight();
        double light = w.light();

        // 能不能安心干活：没怪在近处、血不至于太低
        double safeToAct = hostileDist > 12 && hp > 10 ? 1 : hostileDist > 6 && hp > 14 ? 0.5 : 0;

        // 需求
        double logDeficit = clamp01((8 - logs) / 8);
        double stoneDeficit = clamp01((16 - cobble) / 16);
        double foodItemDeficit = clamp01((3 - foodItems) / 3);
        double hungry = clamp01((14 - food) / 14);

        // 客户端拿不到光照时：天黑就按"确实黑"算
        double dark = light < 0 ? (isNight ? 1 : 0) : clamp01((7 - light) / 7);

        // 前置条件
        boolean hasTable = w.table() > 0;
        boolean hasFurnace = w.furnace() > 0;
        boolean hasPickaxe = w.pickaxe() > 0;
        boolean hasWoodPickaxe = w.woodenPickaxe() > 0;
        boolean hasStonePickaxe = w.stonePickaxe() > 0;
        // 工具快坏了（<30%）→ 提前做备份
        double toolLow = w.toolWorstPercent();
        int needBackupTool = toolLow >= 0 && toolLow < 30 ? 1 : 0;
        double planks = w.planks();
        double sticks = w.sticks();

        // L2 规划：算清楚"以现在的背包，到底能不能做出目标工具"
        Map<String, Integer> planBag = new LinkedHashMap<>();
        planBag.put("oak_log", (int) logs);
        planBag.put("planks", (int) planks);
        planBag.put("stick", (int) sticks);
        planBag.put("cobblestone", (int) cobble);

        // 做哪种工具？没镐/快坏了 -> 木镐；有木镐没石镐 -> 石镐
        String toolTarget = (!hasPickaxe || needBackupTool > 0)
                ? "wooden_pickaxe"
                : (hasWoodPickaxe && !hasStonePickaxe) ? "stone_pickaxe" : "wooden_pickaxe";
        Plan.WithResult toolPlan = Plan.planWith(toolTarget, 1, planBag);

        // L2 -> L1：计划说缺什么，她就更想去找什么
        Map<String, Integer> planMissing = toolPlan.missing();
        int planNeedWood = planMissing.getOrDefault("oak_log", 0) > 0 ? 1 : 0;
        int planNeedCobble = planMissing.getOrDefault("cobblestone", 0) > 0 ? 1 : 0;
        int planNeedIron = planMissing.getOrDefault("iron_ore", 0) > 0 ? 1 : 0;

        // 差 1 个材料还是值得做；差更多就该先去采集
        int missingTotal = 0;
        for (int v : planMissing.values()) missingTotal += v;
        int toolWorth = toolPlan.feasible() || missingTotal <= 1 ? 1 : 0;

        double baseDist = w.baseDist();
        boolean deepUnderground = w.y() > 0 && w.y() < 55;
        int wantHome = baseDist > 40 || (deepUnderground && !hasPickaxe) ? 1 : 0;

        Map<String, Map<String, Double>> out = new LinkedHashMap<>();

        out.put("survive", vec(
                "hpDeficit", clamp01((12 - hp) / 9),
                "foodDeficit", clamp01((12 - food) / 8),
                "hostileNear", hostileDist < 8 ? clamp01(1 - hostileDist / 8) : 0));

        out.put("gather_wood", vec(
                "wantWood", clamp01(logDeficit * safeToAct
                        * clamp01(1 - num(w.failed(), "gather_wood", 0) / 4))));

        out.put("craft_table", vec(
                "wantTable", clamp01((logs >= 1 ? 1 : 0) * (hasTable ? 0 : 1) * safeToAct)));

        // ⚠️ JS 原式：((hasPickaxe?0:1) + (升级项) + needBackupTool > 0 ? 1 : 0)
        //    `>` 比 `?:` 结合紧 —— 整个和先判 >0 再取 1/0，不是三项各自相加后再取。
        int toolTrigger = (hasPickaxe ? 0 : 1)
                + (hasWoodPickaxe && !hasStonePickaxe && cobble >= 3 ? 1 : 0)
                + needBackupTool;
        out.put("craft_tools", vec(
                "wantTools", clamp01((hasTable ? 1 : 0) * (toolTrigger > 0 ? 1 : 0) * toolWorth * safeToAct)));

        out.put("gather_stone", vec(
                "wantStone", clamp01(Math.max(stoneDeficit, planNeedCobble * 0.85) * safeToAct * (hasPickaxe ? 1 : 0))));

        out.put("mine_iron", vec(
                "wantIron", clamp01((hasStonePickaxe ? 1 : 0)
                        * ((planNeedIron > 0 || w.ironIngot() < 3) ? 1 : 0)
                        * safeToAct)));

        out.put("get_food", vec("wantFood", clamp01(foodItemDeficit * hungry)));
        // 🔴 夜间庇护只在"真有地方可躲 / 真有人可找 / 真有威胁"时才算。
        //    以前 wantShelter 只看天黑，于是她在基地里也会选 shelter；
        //    而 shelter 的执行分支是「离家远→回家；玩家近→跟随；都不满足→IDLE」——
        //    结果整夜站着不动、也不打日志（实测 20 秒坐标一动不动）。
        boolean shelterUseful = baseDist > 24 || playerDist < 24 || hostileDist < 12;
        out.put("shelter", vec("wantShelter", clamp01((isNight ? 1 : 0) * dark * (shelterUseful ? 1 : 0))));
        out.put("follow_player", vec(
                "playerNear", playerDist >= 999 ? 0 : clamp01(1 - playerDist / 12)));

        boolean hasFuel = w.coal() > 0 || w.charcoal() > 0 || planks > 0;
        out.put("smelt", vec(
                "wantSmelt", clamp01((hasFurnace && logs > 0 && hasFuel && w.charcoal() < 8 ? 1 : 0) * safeToAct)));

        out.put("craft_furnace", vec(
                "wantFurnace", clamp01((cobble >= 8 && hasTable && !hasFurnace ? 1 : 0) * safeToAct)));

        // 🔴 dig_deeper 必须有镐：空手挖石头**不掉落**（MC 规则），
        //    挖了等于白挖。实测：她闲下来就去空手刨石头，日志里 dug=true 但
        //    [DROP] 附近没有任何掉落物，背包永远是 0。
        boolean canDigStone = hasPickaxe;
        out.put("dig_deeper", vec("wantDig", clamp01(canDigStone ? w.idleSecs() / 45 : 0)));
        out.put("return_home", vec("wantHome", (double) wantHome));
        out.put("idle", vec("bias", 1.0));
        return out;
    }

    /* ------------------------------------------------------------ 效用 --- */

    /** 单个目标的效用 = Σ w·x */
    public static double utilityOf(String goal, Map<String, Map<String, Double>> feats,
                                   Map<String, Map<String, Double>> weights) {
        List<String> spec = GOAL_FEATURES.get(goal);
        if (spec == null) return 0;
        Map<String, Double> w = (weights != null && weights.containsKey(goal))
                ? weights.get(goal) : DEFAULT_WEIGHTS.get(goal);
        Map<String, Double> x = feats == null ? null : feats.get(goal);
        double u = 0;
        for (String k : spec) {
            double wv = w == null ? 0 : w.getOrDefault(k, 0.0);
            double xv = x == null ? 0 : x.getOrDefault(k, 0.0);
            u += wv * xv;
        }
        return u;
    }

    /** 所有目标的效用 */
    public static Map<String, Double> goalUtilities(Map<String, Map<String, Double>> feats,
                                                    Map<String, Map<String, Double>> weights) {
        Map<String, Double> out = new LinkedHashMap<>();
        for (String g : GOALS) out.put(g, utilityOf(g, feats, weights));
        return out;
    }

    /**
     * 选目标。
     *
     * @param blocked 正在退避的目标（连续失败后被临时屏蔽），可为 null
     */
    public static Choice chooseGoal(Feat f, Map<String, Map<String, Double>> weights,
                                    String current, double hysteresis, Set<String> blocked) {
        return chooseGoal(f, weights, current, hysteresis, blocked, null);
    }

    /**
     * 带日程偏好的选目标：效用先乘 Schedule.weightMultiplier(时段, 目标)，
     * 再走滞后/退避/并列规则。phase=null 时行为与旧版完全一致。
     */
    public static Choice chooseGoal(Feat f, Map<String, Map<String, Double>> weights,
                                    String current, double hysteresis, Set<String> blocked,
                                    Schedule.Phase phase) {
        if (weights == null) weights = DEFAULT_WEIGHTS;
        Map<String, Map<String, Double>> feats = goalFeatureVector(f);
        Map<String, Double> utilities = goalUtilities(feats, weights);
        if (phase != null) {
            Map<String, Double> biased = new LinkedHashMap<>();
            for (Map.Entry<String, Double> e : utilities.entrySet()) {
                biased.put(e.getKey(),
                        e.getValue() * Schedule.weightMultiplier(phase, e.getKey()));
            }
            utilities = biased;
        }
        Map<String, Double> scores = new LinkedHashMap<>(utilities);

        // ② 滞后奖励只给"效用本来就 > 0"的目标
        if (current != null && scores.getOrDefault(current, 0.0) > 0) {
            scores.put(current, scores.get(current) + hysteresis);
        }

        // 退避：被屏蔽的目标压到 -inf；但全被屏蔽就退回不屏蔽
        if (blocked != null && !blocked.isEmpty()) {
            boolean anyLeft = false;
            for (String g : GOALS) if (!blocked.contains(g)) anyLeft = true;
            if (anyLeft) {
                for (String g : GOALS) if (blocked.contains(g)) scores.put(g, Double.NEGATIVE_INFINITY);
            }
        }

        // 并列时按 GOALS 固定顺序取第一个
        String best = GOALS.get(0);
        double bestScore = Double.NEGATIVE_INFINITY;
        for (String g : GOALS) {
            double s = scores.getOrDefault(g, Double.NEGATIVE_INFINITY);
            if (s > bestScore) {
                bestScore = s;
                best = g;
            }
        }

        // 效用 <= 0 的目标不该执行：闲下来是诚实的，假装有事做才是空转
        if (!"idle".equals(best) && !(bestScore > 0)) {
            double idleScore = scores.getOrDefault("idle", 0.0);
            if (!(idleScore > 0) || idleScore <= bestScore) best = "idle";
        }

        return new Choice(best, utilities, feats, current != null && !current.equals(best));
    }

    public static Choice chooseGoal(Feat f) {
        return chooseGoal(f, DEFAULT_WEIGHTS, null, 0.15, null);
    }

    /* ---------------------------------------------------------- 帮助 --- */

    private static Map<String, Double> vec(Object... kv) {
        Map<String, Double> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), ((Number) kv[i + 1]).doubleValue());
        }
        return m;
    }

    private static double clamp01(double x) {
        if (Double.isNaN(x) || Double.isInfinite(x)) return 0;
        return Math.max(0, Math.min(1, x));
    }

    private static double num(Map<String, Integer> m, String k, double dflt) {
        if (m == null) return dflt;
        Integer v = m.get(k);
        return v == null ? dflt : v;
    }

    /** 把所有目标名放进一个集合（调试/测试用） */
    public static Set<String> allGoals() {
        return new LinkedHashSet<>(GOALS);
    }
}
