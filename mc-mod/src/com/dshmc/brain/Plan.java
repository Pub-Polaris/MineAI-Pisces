package com.dshmc.brain;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * L2 规划层：合成链搜索。
 *
 * 移植自 brain2/plan.mjs。**逻辑逐条照搬，不改语义** ——
 * 两边对同一批夹具必须给出同样的结果，否则谈不上"移植"。
 *
 * 核心能力：给定"想要 X 个某物"，算出
 *   · 总共需要多少原始材料（expand / planFor）
 *   · 现在背包里还缺什么、还要合成几步（planWith，会真的从背包里扣）
 *
 * 配方数据来源：minecraft.wiki 的 {{Crafting}} 模板原文，逐条核对过（见 RECIPES 注释）。
 */
public final class Plan {

    /** 一次合成产出多个的，必须显式写产出量 —— 否则成本会算错 */
    public static final String YIELD = "__yield";

    /**
     * 配方表。key = 产物，value = {材料: 数量, __yield: 产出量}。
     *
     * 数据来源：minecraft.wiki（2026-11-29 核对）
     *   Crafting Table  A2/B2/A3/B3=Any Planks        -> 4 木板
     *   Stick           B2/B3=Any Planks              -> 2 木板 产 4 根
     *   Wooden Pickaxe  A1/B1/C1=Planks + B2/B3=Stick -> 3 木板 + 2 木棍
     *   Planks          1 log -> 4 planks
     *   Iron Pickaxe    3 iron ingot + 2 sticks
     *   Torch           1 stick + 1 coal -> 4
     */
    public static final Map<String, Map<String, Integer>> RECIPES = new LinkedHashMap<>();

    /** 熔炼表：输入 -> 产出（1 换 1，燃料另算） */
    public static final Map<String, String> SMELT = new LinkedHashMap<>();

    /** 认作"原始材料"的东西：不再往下拆 */
    public static final Set<String> RAW = new LinkedHashSet<>();

    static {
        rec("planks", YIELD, 4, "oak_log", 1);
        rec("stick", YIELD, 4, "planks", 2);
        rec("crafting_table", "planks", 4);
        rec("furnace", "cobblestone", 8);
        rec("chest", "planks", 8);
        rec("wooden_pickaxe", "planks", 3, "stick", 2);
        rec("stone_pickaxe", "cobblestone", 3, "stick", 2);
        rec("wooden_sword", "planks", 2, "stick", 1);
        rec("stone_sword", "cobblestone", 2, "stick", 1);
        rec("wooden_axe", "planks", 3, "stick", 2);
        rec("stone_axe", "cobblestone", 3, "stick", 2);
        rec("torch", YIELD, 4, "stick", 1, "coal", 1);
        rec("iron_pickaxe", "iron_ingot", 3, "stick", 2);
        rec("iron_sword", "iron_ingot", 2, "stick", 1);
        rec("iron_axe", "iron_ingot", 3, "stick", 2);
        rec("bucket", "iron_ingot", 3);
        rec("bed", "wool", 3, "planks", 3);

        SMELT.put("iron_ore", "iron_ingot");
        SMELT.put("raw_iron", "iron_ingot");
        SMELT.put("copper_ore", "copper_ingot");
        SMELT.put("raw_copper", "copper_ingot");
        SMELT.put("gold_ore", "gold_ingot");
        SMELT.put("raw_gold", "gold_ingot");
        SMELT.put("sand", "glass");
        SMELT.put("cobblestone", "stone");
        SMELT.put("oak_log", "charcoal");
        SMELT.put("clay_ball", "brick");
        // 熟食（人类会烤肉再吃）
        SMELT.put("beef", "cooked_beef");
        SMELT.put("porkchop", "cooked_porkchop");
        SMELT.put("mutton", "cooked_mutton");
        SMELT.put("chicken", "cooked_chicken");
        SMELT.put("rabbit", "cooked_rabbit");
        SMELT.put("cod", "cooked_cod");
        SMELT.put("salmon", "cooked_salmon");
        SMELT.put("potato", "baked_potato");

        RAW.addAll(List.of(
                "oak_log", "birch_log", "spruce_log", "jungle_log", "acacia_log", "dark_oak_log",
                "cobblestone", "coal", "charcoal", "wool", "sand", "clay_ball",
                "iron_ore", "copper_ore", "gold_ore", "raw_iron", "raw_copper", "raw_gold", "clay"));
    }

    /** 语法糖：rec(name, k1,v1, k2,v2, ...)，其中 __yield 用 YIELD 传 */
    private static void rec(String out, Object... kv) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), ((Number) kv[i + 1]).intValue());
        }
        RECIPES.put(out, m);
    }

    private Plan() {}

    /* ------------------------------------------------------------ 展开 --- */

    /** expand 的结果 */
    public record Expanded(Map<String, Integer> raw, boolean craftable, List<String> unknown) {}

    /** 把「需要 n 个 target」展开成原始材料需求表 */
    public static Expanded expand(String target, int n) {
        return expand(target, n, 0);
    }

    public static Expanded expand(String target, int n, int depth) {
        if (depth > 12) {
            return new Expanded(new LinkedHashMap<>(), false, List.of(target + "(太深)"));
        }
        Map<String, Integer> recipe = RECIPES.get(target);
        if (recipe == null) {
            // 没有合成配方：可能是原始材料，也可能是**熔炼**产物
            //（铁锭不是挖出来的，是烧铁矿来的 —— 当成原始材料就不会说"要先挖矿"）
            if (!RAW.contains(target)) {
                String src = smeltSource(target);
                if (src != null) {
                    Expanded sub = expand(src, n, depth + 1);
                    return new Expanded(sub.raw, sub.craftable, sub.unknown);
                }
            }
            Map<String, Integer> raw = new LinkedHashMap<>();
            raw.put(target, n);
            return new Expanded(raw, true, List.of());
        }
        int yieldN = Math.max(1, recipe.getOrDefault(YIELD, 1));
        int times = ceilDiv(n, yieldN);
        Map<String, Integer> raw = new LinkedHashMap<>();
        List<String> unknown = new ArrayList<>();
        boolean craftable = true;
        for (Map.Entry<String, Integer> e : recipe.entrySet()) {
            if (YIELD.equals(e.getKey())) continue;
            Expanded sub = expand(e.getKey(), e.getValue() * times, depth + 1);
            craftable = craftable && sub.craftable;
            unknown.addAll(sub.unknown);
            for (Map.Entry<String, Integer> r : sub.raw.entrySet()) {
                raw.merge(r.getKey(), r.getValue(), Integer::sum);
            }
        }
        return new Expanded(raw, craftable, unknown);
    }

    /* ---------------------------------------------------------- 规划 --- */

    /** planFor 的结果 */
    public record Planned(String target, int need, Map<String, Integer> cost,
                          Map<String, Integer> missing, boolean feasible, List<String> blockers) {}

    /** 为了做出 target ×n，现在缺什么（只看原始材料总量，会高估） */
    public static Planned planFor(String target, Map<String, Integer> inv, int n) {
        Map<String, Integer> bag = normalize(inv);
        Map<String, Integer> cost;
        List<String> unknowns = new ArrayList<>();
        if (RECIPES.containsKey(target) || RAW.contains(target)) {
            Expanded e = expand(target, n, 0);
            cost = e.raw();
            unknowns = e.unknown();
        } else {
            // 不认识的产物：当作 1:1（比如 mod 侧才能查的配方）
            cost = new LinkedHashMap<>();
            cost.put(target, n);
        }
        Map<String, Integer> missing = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> e : cost.entrySet()) {
            int have = bag.getOrDefault(e.getKey(), 0);
            if (have < e.getValue()) missing.put(e.getKey(), e.getValue() - have);
        }
        Set<String> known = new LinkedHashSet<>();
        known.addAll(RECIPES.keySet());
        known.addAll(RAW);
        List<String> blockers = new ArrayList<>();
        for (String k : missing.keySet()) if (!known.contains(k)) blockers.add(k);
        blockers.addAll(unknowns);
        return new Planned(target, n, cost, missing, missing.isEmpty(), blockers);
    }

    /** planWith 的结果 */
    public record WithResult(Map<String, Integer> missing, Map<String, Integer> steps,
                             boolean feasible, List<String> blockers) {}

    /** 带背包的递归规划：真的从背包里扣，扣不到了才继续往下拆 */
    public static WithResult planWith(String target, int n, Map<String, Integer> inv) {
        Map<String, Integer> bag = normalize(inv);
        Map<String, Integer> steps = new LinkedHashMap<>();
        Map<String, Integer> missing = new LinkedHashMap<>();
        List<String> unknown = new ArrayList<>();
        boolean[] ok = {true};

        take(target, n, 0, bag, steps, missing, unknown, ok);
        return new WithResult(missing, steps, ok[0], unknown);
    }

    private static void take(String item, int want, int d, Map<String, Integer> bag,
                             Map<String, Integer> steps, Map<String, Integer> missing,
                             List<String> unknown, boolean[] ok) {
        if (d > 12) {
            missing.merge(item, want, Integer::sum);
            ok[0] = false;
            return;
        }
        int have = bag.getOrDefault(item, 0);
        int use = Math.min(have, want);
        bag.put(item, have - use);
        int rest = want - use;
        if (rest <= 0) return;

        Map<String, Integer> recipe = RECIPES.get(item);
        if (recipe == null) {
            // 没有合成配方：先看能不能靠熔炼拿到（铁锭 <- 铁矿）
            if (!RAW.contains(item)) {
                String src = smeltSource(item);
                if (src != null) {
                    take(src, rest, d + 1, bag, steps, missing, unknown, ok);
                    return;
                }
            }
            missing.merge(item, rest, Integer::sum);
            if (!RAW.contains(item)) unknown.add(item);
            ok[0] = false;
            return;
        }
        int yieldN = Math.max(1, recipe.getOrDefault(YIELD, 1));
        int times = ceilDiv(rest, yieldN);
        steps.merge(item, times, Integer::sum);
        // 🔴 一次合成产出的余料要**还回背包**给后面的兄弟节点用。
        //    不还的话会重复计算：1 木板 + 1 原木时，"木镐要 3 木板" 与
        //    "2 木棍要 2 木板" 会各算一次原木 → 报缺 2 个（实际只缺 1 个）。
        int surplus = times * yieldN - rest;
        if (surplus > 0) bag.merge(item, surplus, Integer::sum);
        for (Map.Entry<String, Integer> e : recipe.entrySet()) {
            if (YIELD.equals(e.getKey())) continue;
            take(e.getKey(), e.getValue() * times, d + 1, bag, steps, missing, unknown, ok);
        }
    }

    /* ---------------------------------------------------------- 帮助 --- */

    /** 背包里各种原木统一当成 oak_log 算（都是木头） */
    public static Map<String, Integer> normalize(Map<String, Integer> inv) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (inv == null) return out;
        for (Map.Entry<String, Integer> e : inv.entrySet()) {
            int n = e.getValue() == null ? 0 : e.getValue();
            if (n <= 0) continue;
            String k = e.getKey();
            if (k.endsWith("_log")) out.merge("oak_log", n, Integer::sum);
            else out.merge(k, n, Integer::sum);
        }
        return out;
    }

    /** 反查：某个产物能不能靠熔炼得到（返回输入物） */
    public static String smeltSource(String item) {
        for (Map.Entry<String, String> e : SMELT.entrySet()) {
            if (e.getValue().equals(item)) return e.getKey();
        }
        return null;
    }

    /** 给人看的一句话："做 X 还差 2 cobblestone、1 oak log" */
    public static String describePlan(Planned p) {
        if (p == null) return "";
        if (p.feasible()) return p.target() + " 的材料齐了";
        StringBuilder sb = new StringBuilder("做 " + p.target() + " 还差 ");
        boolean first = true;
        for (Map.Entry<String, Integer> e : p.missing().entrySet()) {
            if (!first) sb.append("、");
            first = false;
            sb.append(e.getValue()).append(' ').append(e.getKey().replace('_', ' '));
        }
        return sb.toString();
    }

    private static int ceilDiv(int a, int b) {
        return (a + b - 1) / b;
    }
}
