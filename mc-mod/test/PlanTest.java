import com.dshmc.brain.Plan;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Plan / Vocab 的单测（纯 Java，不依赖 Minecraft）。
 *
 * 用例逐条对应 tests/plan.test.mjs —— 移植的判据是"同一批夹具给同样结果"，
 * 所以断言值和 JS 版保持一致。数字对不上就是移植错了。
 *
 * 跑法：node tools/test-brain.mjs
 */
public final class PlanTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        System.out.println("  Plan/Vocab 单测");

        // ── 产出量（写错过一次：planks 当 1:1 导致木镐成本从 2 原木算成 5）
        t("木棍一次产 4 根", Plan.RECIPES.get("stick").get(Plan.YIELD) == 4);
        t("木板一次产 4 块", Plan.RECIPES.get("planks").get(Plan.YIELD) == 4);
        t("火把一次产 4 个", Plan.RECIPES.get("torch").get(Plan.YIELD) == 4);
        t("工作台要 4 木板", Plan.RECIPES.get("crafting_table").get("planks") == 4);
        t("熔炉要 8 圆石", Plan.RECIPES.get("furnace").get("cobblestone") == 8);
        t("木镐要 3 木板", Plan.RECIPES.get("wooden_pickaxe").get("planks") == 3);
        t("木镐要 2 木棍", Plan.RECIPES.get("wooden_pickaxe").get("stick") == 2);

        // ── 展开：木镐总共要 2 原木（3 木板 + 2 木棍）
        var wp = Plan.expand("wooden_pickaxe", 1, 0);
        t("木镐要 2 原木", wp.raw().getOrDefault("oak_log", 0) == 2, String.valueOf(wp.raw()));

        // ── 熔炼链：铁锭不是挖出来的
        var ip = Plan.expand("iron_pickaxe", 1, 0);
        t("铁镐要 3 铁矿", ip.raw().getOrDefault("iron_ore", 0) == 3, String.valueOf(ip.raw()));
        t("铁镐要 1 原木", ip.raw().getOrDefault("oak_log", 0) == 1, String.valueOf(ip.raw()));

        var bucket = Plan.expand("bucket", 1, 0);
        t("桶要 3 铁矿", bucket.raw().getOrDefault("iron_ore", 0) == 3, String.valueOf(bucket.raw()));

        var bed = Plan.expand("bed", 1, 0);
        t("床要 3 羊毛", bed.raw().getOrDefault("wool", 0) == 3, String.valueOf(bed.raw()));

        // ── planFor：缺什么
        var p1 = Plan.planFor("iron_pickaxe", Map.of(), 1);
        t("空背包做铁镐缺铁矿而不是铁锭",
                p1.missing().getOrDefault("iron_ore", 0) == 3, String.valueOf(p1.missing()));

        // ── planWith：真的从背包里扣
        var w1 = Plan.planWith("wooden_pickaxe", 1, Map.of());
        t("空背包做木镐缺 2 原木", w1.missing().getOrDefault("oak_log", 0) == 2, String.valueOf(w1.missing()));

        // 🔴 余料回填：1 原木 = 4 木板，加手上 1 木板 = 5 木板，木镐刚好够（3 木板 + 2 木棍料）
        //    不回填的话会算成"缺 2 原木"，这里必须判**可行**。
        Map<String, Integer> bag = new LinkedHashMap<>();
        bag.put("oak_log", 1);
        bag.put("planks", 1);
        var w2 = Plan.planWith("wooden_pickaxe", 1, bag);
        t("1 原木 + 1 木板 -> 木镐刚好够（余料回填）", w2.feasible(), String.valueOf(w2.missing()));

        // 只有 1 原木（4 木板）就差一块木板 -> 缺 1 原木
        var w2b = Plan.planWith("wooden_pickaxe", 1, Map.of("oak_log", 1));
        t("只有 1 原木 -> 缺 1 原木",
                w2b.missing().getOrDefault("oak_log", 0) == 1, String.valueOf(w2b.missing()));

        // 有 3 铁锭 -> 可行
        Map<String, Integer> bag2 = new LinkedHashMap<>();
        bag2.put("iron_ingot", 3);
        bag2.put("oak_log", 4);
        var w3 = Plan.planWith("iron_pickaxe", 1, bag2);
        t("有 3 铁锭做铁镐可行", w3.feasible(), String.valueOf(w3.missing()));

        // 有铁矿也行（会走熔炼）
        Map<String, Integer> bag3 = new LinkedHashMap<>();
        bag3.put("iron_ore", 3);
        bag3.put("oak_log", 4);
        var w4 = Plan.planWith("iron_pickaxe", 1, bag3);
        t("有 3 铁矿做铁镐可行", w4.feasible(), String.valueOf(w4.missing()));

        // ── 原木归一化：桦木也算木头
        var w5 = Plan.planWith("wooden_pickaxe", 1, Map.of("birch_log", 2));
        t("2 桦木原木够做木镐", w5.feasible(), String.valueOf(w5.missing()));

        System.out.println("\n  Plan/Vocab: " + pass + " passed / " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static void t(String name, boolean cond) {
        t(name, cond, "");
    }

    private static void t(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
        } else {
            fail++;
            System.out.println("    FAIL " + name + (detail.isEmpty() ? "" : "  (" + detail + ")"));
        }
    }

    private PlanTest() {}
}
