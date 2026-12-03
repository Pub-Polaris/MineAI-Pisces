import com.dshmc.brain.Action;
import com.dshmc.brain.Decide;
import com.dshmc.brain.Feature;
import com.dshmc.brain.Reflex;

import java.util.Map;

/**
 * Decide / Reflex 单测 —— 对应 tests/decide.test.mjs + tests/reflex.test.mjs 的关键用例。
 *
 * 重点：
 *   · 反射有否决权，且优先级顺序对（掉虚空 > 溺水 > 岩浆 > 濒死 > 饿）
 *   · 目标 → 动作的几条容易错的分支（石镐升级、饿了去打猎、闲着别发呆）
 */
public final class DecideTest {

    private static int pass = 0;
    private static int fail = 0;

    /** 安全、资源齐全、有铁锭 */
    private static Feature good() {
        return new Feature(70, false, "grass_block", 20, 20, 999,
                2, 8, 20, 1, 1, 1, 1, 1, 90,
                2, 2, 0, 8, 3, false, 15, 999, null, 0, 0, 0, 0, Map.of());
    }

    public static void main(String[] args) {
        System.out.println("  Decide/Reflex 单测");

        // ── 反射优先级
        t("掉虚空 -> void_fall", reflexName(-70, false, "stone", 20) .equals("void_fall"),
                reflexName(-70, false, "stone", 20));
        t("溺水 -> drowning", reflexName(50, true, "stone", 20).equals("drowning"),
                reflexName(50, true, "stone", 20));
        t("脚下岩浆 -> lava_below", reflexName(70, false, "lava", 20).equals("lava_below"),
                reflexName(70, false, "lava", 20));
        t("安全环境无反射", Reflex.check(good()).veto() == false, "veto=" + Reflex.check(good()).veto());

        // 濒死 + 怪贴脸
        var crit = new Feature(70, false, "grass_block", 5, 20, 4,
                2, 8, 20, 1, 1, 1, 1, 1, 90, 2, 2, 0, 8, 3, false, 15, 999, null, 0, 0, 0, 0, Map.of());
        t("血 5 + 怪 4 格 -> critical_hp", Reflex.check(crit).name().equals("critical_hp"),
                String.valueOf(Reflex.check(crit).name()));

        // 饿且有吃的 -> hungry（反射，不等目标层）
        var hungry = new Feature(70, false, "grass_block", 20, 8, 999,
                2, 8, 20, 1, 1, 1, 1, 1, 90, 2, 2, 0, 8, 3, false, 15, 999, null, 0, 0, 0, 0, Map.of());
        t("饿且有吃的 -> hungry", Reflex.check(hungry).name().equals("hungry"),
                String.valueOf(Reflex.check(hungry).name()));

        // 饿但没吃的 -> 不该触发 hungry（否则 EAT 空转）
        var hungryNoFood = new Feature(70, false, "grass_block", 20, 8, 999,
                0, 8, 20, 1, 1, 1, 1, 1, 90, 2, 2, 0, 8, 3, false, 15, 999, null, 0, 0, 0, 0, Map.of());
        t("饿但没吃的 -> 不触发 hungry", !"hungry".equals(Reflex.check(hungryNoFood).name()),
                String.valueOf(Reflex.check(hungryNoFood).name()));

        // 低饱食但 hp 还高 -> low_food_hunt（审计 #4：food=10 时旧逻辑不找吃的）
        var lowFoodNoFood = new Feature(70, false, "grass_block", 20, 10, 999,
                0, 8, 20, 1, 1, 1, 1, 1, 90, 2, 2, 0, 8, 3, false, 15, 999, null, 0, 0, 0, 0, Map.of());
        t("低饱食没吃的 -> low_food_hunt", Reflex.check(lowFoodNoFood).name().equals("low_food_hunt"),
                String.valueOf(Reflex.check(lowFoodNoFood).name()));

        // ── 目标 → 动作
        t("全够 -> 动作不是 IDLE（会 WANDER）",
                !"IDLE".equals(Decide.decide(good()).action().type()),
                Decide.decide(good()).action().type());

        // 有木镐 + 3 圆石 -> 升石镐
        var upg = new Feature(70, false, "grass_block", 20, 20, 999,
                2, 2, 3, 1, 0, 1, 1, 0, 60,
                1, 0, 0, 0, 0, false, 15, 999, null, 0, 0, 0, 0, Map.of());
        Action a1 = Decide.goalToAction("craft_tools", upg);
        t("有木镐+3圆石 -> 做石镐", "stone_pickaxe".equals(a1.item()), String.valueOf(a1.item()));

        // 饿了没吃的 -> HUNT
        var noFood = new Feature(70, false, "grass_block", 20, 14, 999,
                0, 8, 20, 1, 1, 1, 1, 1, 90, 2, 2, 0, 8, 3, false, 15, 999, null, 0, 0, 0, 0, Map.of());
        Action a2 = Decide.goalToAction("get_food", noFood);
        t("饿了没吃的 -> HUNT", "HUNT".equals(a2.type()), a2.type());

        // 闲着 -> WANDER 而不是 IDLE
        Action a3 = Decide.goalToAction("idle", good());
        t("idle -> WANDER（别站着发呆）", "WANDER".equals(a3.type()), a3.type());

        // 生存：怪贴脸且血够 -> ATTACK
        var threat = new Feature(70, false, "grass_block", 17, 20, 4,
                2, 8, 20, 1, 1, 1, 1, 1, 90, 2, 2, 0, 8, 3, false, 15, 999, null, 0, 0, 0, 0, Map.of());
        t("怪贴脸血够 -> ATTACK", "ATTACK".equals(Decide.goalToAction("survive", threat).type()),
                Decide.goalToAction("survive", threat).type());

        // 生存：饿到 8 且完全没吃的 -> ESCALATE（要问，别硬撑）
        //   ⚠️ 别用 food=14 的夹具：14 不算饿，会一路落到最后那条 ATTACK。
        var starve = new Feature(70, false, "grass_block", 20, 8, 999,
                0, 8, 20, 1, 1, 1, 1, 1, 90, 2, 2, 0, 8, 3, false, 15, 999, null, 0, 0, 0, 0, Map.of());
        t("饿到 8 没吃的 -> ESCALATE", "ESCALATE".equals(Decide.goalToAction("survive", starve).type()),
                Decide.goalToAction("survive", starve).type());

        // 生存：怪有距离但不够近 -> 不要空挥 ATTACK（语料里 survive 成功率只有 36% 的根因）
        var farThreat = new Feature(70, false, "grass_block", 20, 20, 9.8,
                0, 0, 0, 0, 0, 0, 0, 0, -1, 0, 0, 0, 0, 0, false, 15, 999, null, 0, 0, 0, 0, Map.of());
        t("怪 9.8 格 -> survive 不空挥", !"ATTACK".equals(
                Decide.goalToAction("survive", farThreat).type()),
                Decide.goalToAction("survive", farThreat).type());

        // 风险启动门槛（A1）：夜里/虚弱时不该开始长途采集
        var nightFar = new Feature(70, false, "grass_block", 20, 20, 999,
                0, 0, 0, 0, 0, 0, 0, 0, -1, 0, 0, 0, 0, 0,
                true, 5, 999, null, 30, 30, 20, 0, Map.of());
        var home = new com.dshmc.brain.Motive.Anchor("h1", "home", 100, 64, 100,
                null, null, 0, 0, 0);
        var motiveFar = new com.dshmc.brain.Motive.Input(20, 20, 20, false, true,
                java.util.List.of(home), java.util.List.of(), java.util.List.of(),
                java.util.Map.of(), 0, 0);
        var gate1 = com.dshmc.brain.Decide.riskGate(nightFar, "gather_wood", motiveFar);
        t("夜里离家 20 格 -> 回家而不是砍树", gate1 != null && "GOTO".equals(gate1.type())
                && gate1.x() != null && gate1.x() == 100.0, String.valueOf(gate1));

        var motiveNear = new com.dshmc.brain.Motive.Input(20, 20, 2, false, true,
                java.util.List.of(home), java.util.List.of(), java.util.List.of(),
                java.util.Map.of(), 0, 0);
        t("夜里在家附近 -> 待着", "IDLE".equals(
                String.valueOf(com.dshmc.brain.Decide.riskGate(nightFar, "gather_wood", motiveNear).type())),
                "no");

        var daySafe = new Feature(70, false, "grass_block", 20, 20, 999,
                0, 0, 0, 0, 0, 0, 0, 0, -1, 0, 0, 0, 0, 0,
                false, 15, 999, null, 0, 0, 0, 0, Map.of());
        t("白天满血 -> 不拦采集", com.dshmc.brain.Decide.riskGate(daySafe, "gather_wood", null) == null,
                "gated");

        var weakWithFood = new Feature(70, false, "grass_block", 6, 20, 999,
                2, 0, 0, 0, 0, 0, 0, 0, -1, 0, 0, 0, 0, 0,
                false, 15, 999, null, 0, 0, 0, 0, Map.of());
        t("低血有食物 -> 先吃", "EAT".equals(
                String.valueOf(com.dshmc.brain.Decide.riskGate(weakWithFood, "gather_wood", null).type())),
                "no");

        // A4 低血进食：hp<10 + 有食物 + 怪不在近战范围 -> 吃
        var lowHpFar = new Feature(70, false, "grass_block", 8, 16, 999,
                2, 0, 0, 0, 0, 0, 0, 0, -1, 0, 0, 0, 0, 0, false, 15, 999, null, 0, 0, 0, 0, Map.of());
        var hitEat = Reflex.check(lowHpFar);
        var lowHpFull = new Feature(70, false, "grass_block", 8, 20, 999,
                2, 0, 0, 0, 0, 0, 0, 0, -1, 0, 0, 0, 0, 0, false, 15, 999, null, 0, 0, 0, 0, Map.of());
        t("低血但 food 20 -> 不空吃（靠回血）",
                !(Reflex.check(lowHpFull).veto() && "low_hp_eat".equals(Reflex.check(lowHpFull).name())),
                "ate");
        t("低血+有食物+怪远 -> low_hp_eat", hitEat.veto() && "low_hp_eat".equals(hitEat.name()),
                hitEat.veto() ? hitEat.name() : "none");

        var lowHpNoFood = new Feature(70, false, "grass_block", 8, 20, 999,
                0, 0, 0, 0, 0, 0, 0, 0, -1, 0, 0, 0, 0, 0, false, 15, 999, null, 0, 0, 0, 0, Map.of());
        t("低血但没食物 -> 不触发 low_hp_eat",
                !(Reflex.check(lowHpNoFood).veto() && "low_hp_eat".equals(Reflex.check(lowHpNoFood).name())),
                "hit");

        var lowHpNear = new Feature(70, false, "grass_block", 8, 20, 3,
                2, 0, 0, 0, 0, 0, 0, 0, -1, 0, 0, 0, 0, 0, false, 15, 999, null, 0, 0, 0, 0, Map.of());
        t("低血且怪贴脸 -> 不吃（先跑）",
                !(Reflex.check(lowHpNear).veto() && "low_hp_eat".equals(Reflex.check(lowHpNear).name())),
                "ate");

        // A3 目标承诺：刚选的目标在 minCommitMs 内不换（除非被否决/屏蔽）
        var commitWorld = new Feature(70, false, "grass_block", 20, 20, 999,
                0, 0, 0, 0, 0, 0, 0, 0, -1, 0, 0, 0, 0, 0,
                false, 15, 999, null, 0, 0, 0, 0, Map.of());
        var early = Decide.decide(commitWorld, com.dshmc.brain.Goals.DEFAULT_WEIGHTS, "gather_stone",
                0.15, java.util.Set.of(), null, 200, 5000);
        t("承诺期内保持 gather_stone", "gather_stone".equals(early.goal())
                        && early.rule().startsWith("commit:"),
                early.goal() + "/" + early.rule());
        var late = Decide.decide(commitWorld, com.dshmc.brain.Goals.DEFAULT_WEIGHTS, "gather_stone",
                0.15, java.util.Set.of(), null, 60000, 5000);
        t("承诺期外允许换目标", !"commit:gather_stone".equals(late.rule()),
                late.goal() + "/" + late.rule());

        // A: 动机也要吃失败退避 —— 被 BLOCKED 的执念目标不能再被动机层覆盖
        var obs = new com.dshmc.brain.Motive.Obsession("o1", "测试执念", "gather_stone",
                "inventory:cobblestone", 999, 0, 0, 0, false);
        var miObs = new com.dshmc.brain.Motive.Input(20, 20, 20, false, false,
                java.util.List.of(), java.util.List.of(), java.util.List.of(obs),
                java.util.Map.of(), 0, 0);
        var backedOff = Decide.decide(daySafe, com.dshmc.brain.Goals.DEFAULT_WEIGHTS,
                null, 0.15, java.util.Set.of("gather_stone"), miObs);
        t("退避中的执念不被动机覆盖", !"motive".equals(backedOff.basis()),
                backedOff.basis() + "/" + backedOff.rule());
        var notBackedOff = Decide.decide(daySafe, com.dshmc.brain.Goals.DEFAULT_WEIGHTS,
                null, 0.15, java.util.Set.of(), miObs);
        t("没退避时执念仍然生效", "motive".equals(notBackedOff.basis()),
                notBackedOff.basis() + "/" + notBackedOff.rule());

        // 反射动作映射：JUMP -> SURFACE
        t("反射 JUMP 映射成 SURFACE",
                "SURFACE".equals(Action.fromReflex(Action.jump("drowning")).type()),
                Action.fromReflex(Action.jump("drowning")).type());

        System.out.println("\n  Decide/Reflex: " + pass + " passed / " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    /** 造一个只改环境的最小 Feature，返回命中的反射名（没命中返回 "none"） */
    private static String reflexName(double y, boolean inWater, String below, double hp) {
        Feature f = new Feature(y, inWater, below, hp, 20, 999,
                0, 0, 0, 0, 0, 0, 0, 0, -1, 0, 0, 0, 0, 0,
                false, 15, 999, null, 0, 0, 0, 0, Map.of());
        var h = Reflex.check(f);
        return h.veto() ? h.name() : "none";
    }

    private static void t(String name, boolean cond, String detail) {
        if (cond) pass++;
        else {
            fail++;
            System.out.println("    FAIL " + name + "  (got " + detail + ")");
        }
    }

    private DecideTest() {}
}
