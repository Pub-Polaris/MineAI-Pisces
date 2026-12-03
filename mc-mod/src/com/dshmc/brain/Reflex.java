package com.dshmc.brain;

import java.util.ArrayList;
import java.util.List;

/**
 * L0 反射层 —— 保命，不是决策。
 *
 * 它永远最高优先、永不学习、永不被目标层覆盖。
 * 语义是**否决权**（veto）：危险时目标挂起，不是取消。
 *
 * 规则表顺序即优先级（越靠前越致命）。这里只写"必须立刻脱离什么"，
 * 不写"想做什么"。
 *
 * 移植自 brain2/reflex.mjs。
 */
public final class Reflex {

    /** 单条反射规则 */
    public interface Rule {
        String name();

        boolean when(Feature f);

        Action act(Feature f);
    }

    /** 检查结果 */
    public record Hit(boolean veto, String name, Action action) {
        public static Hit none() {
            return new Hit(false, null, null);
        }
    }

    /** 规则表（顺序 = 优先级） */
    public static final List<Rule> REFLEXES = new ArrayList<>();

    static {
        // 掉出世界：已无解，唯一正确动作是停手并上报
        add("void_fall", f -> f.y() < -60, f -> Action.stop("void_fall"));

        // 溺水：在水里且 Y 偏低
        add("drowning", f -> f.inWater() && f.y() < 62, f -> Action.jump("drowning"));

        // 脚下是岩浆：先离开，什么都别管
        add("lava_below", f -> f.below() != null && f.below().contains("lava"),
                f -> Action.moveAway(8, "lava_below"));

        // 🔴 低血 + 有食物 + 怪不在近战范围 → 先吃（v2 语料：hp2.7 顶着 27 个食物好几分钟）
        //    放在 critical_hp 之前：怪 6~10 格时吃（人也会先啃一口再跑），
        //    怪 <6 格时交给下面的 FLEE。
        //    🔴 还要 food<18：food 已经 20 时吃东西没收益（还会每 500ms 空吃一次），
        //       这时靠自然回血就行（实测 hp8/food20 会刷 [EAT] 日志）。
        add("low_hp_eat", f -> f.hp() < 10 && f.foodItems() > 0 && f.food() < 18
                        && f.hostileDist() >= 6, f -> Action.eat());

        // 濒死且有怪贴脸
        add("critical_hp", f -> f.hp() <= 6 && f.hostileDist() < 10,
                f -> Action.flee("critical_hp"));

        // 饿到影响回血了，且身上有食物 → 立刻吃（生理反射，不该跟砍树比分数）
        add("hungry", f -> f.food() <= 10 && f.foodItems() > 0, f -> Action.eat());

        // 很饿但身上没食物：白天先去打动物（审计 #4 实测 food=10、hp 还高，
        // low_hp_hunt 要等 hp<14 才触发，结果饿到掉血才动）。
        add("low_food_hunt", f -> f.food() <= 10 && f.foodItems() == 0
                        && f.hostileDist() > 8 && !f.isNight(),
                f -> Action.hunt());

        // 血低但没吃的、也不饿：白天先去打点吃的（食物>=18 才会自然回血）
        add("low_hp_hunt", f -> f.hp() < 14 && f.food() < 18 && f.foodItems() == 0
                        && f.hostileDist() > 8 && !f.isNight(),
                f -> Action.hunt());
    }

    private static void add(String name, java.util.function.Predicate<Feature> when,
                            java.util.function.Function<Feature, Action> act) {
        REFLEXES.add(new Rule() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public boolean when(Feature f) {
                return when.test(f);
            }

            @Override
            public Action act(Feature f) {
                return act.apply(f);
            }
        });
    }

    private Reflex() {}

    /**
     * 检查是否需要反射介入。
     * 单条规则抛异常不影响其它规则（沿用 JS 的 try/catch 语义）。
     */
    public static Hit check(Feature f) {
        if (f == null) return Hit.none();
        for (Rule r : REFLEXES) {
            boolean hit;
            try {
                hit = r.when(f);
            } catch (Throwable t) {
                hit = false;
            }
            if (!hit) continue;
            Action a;
            try {
                a = r.act(f);
            } catch (Throwable t) {
                a = Action.stop(r.name());
            }
            return new Hit(true, r.name(), a);
        }
        return Hit.none();
    }

    /** 规则名（调试/测试） */
    public static List<String> names() {
        List<String> out = new ArrayList<>();
        for (Rule r : REFLEXES) out.add(r.name());
        return out;
    }
}
