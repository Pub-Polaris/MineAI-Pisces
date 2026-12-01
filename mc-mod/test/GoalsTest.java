import com.dshmc.brain.Goals;
import com.dshmc.brain.Schedule;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Goals 单测 —— 逐条对应 tests/goals.test.mjs 的关键用例。
 *
 * 重点是两条设计教训：
 *   ① 前置条件相乘（资源够了不能还在挖）
 *   ② 滞后只给正效用目标（不能钉在归零目标上）
 */
public final class GoalsTest {

    private static int pass = 0;
    private static int fail = 0;

    /** 造一个"什么都够、很安全"的特征，再按需覆盖 */
    private static Goals.Feat good() {
        return new Goals.Feat(
                20, 20,          // hp, food
                8, 20, 2,        // logs, cobble, foodItems
                999, 999,        // hostileDist, playerDist
                false, 15,       // isNight, light
                1, 1, 1, 1, 1,   // table, furnace, pickaxe, woodenPickaxe, stonePickaxe
                90,              // toolWorstPercent
                2, 2, 0, 8, 3,   // planks, sticks, coal, charcoal, ironIngot（铁锭也够）
                0, 70, 0,        // baseDist, y, idleSecs
                Map.of());
    }

    public static void main(String[] args) {
        System.out.println("  Goals 单测");

        // 全都够 -> idle（不该假装有事做）
        // 日程：同一份"缺矿"特征，白天/夜里 mine_iron 分数应被乘 1.25 / 0.5
        Goals.Feat needMine = new Goals.Feat(
                20, 20, 4, 4, 2, 999, 999, false, 15,
                1, 1, 1, 1, 1, 90,
                2, 2, 0, 0, 0, 0, 70, 0, Map.of());
        double rawMine = Goals.chooseGoal(needMine, Goals.DEFAULT_WEIGHTS, null, 0, null)
                .scores().getOrDefault("mine_iron", 0.0);
        double dayMine = Goals.chooseGoal(needMine, Goals.DEFAULT_WEIGHTS, null, 0, null,
                Schedule.Phase.DAY).scores().getOrDefault("mine_iron", 0.0);
        double nightMine = Goals.chooseGoal(needMine, Goals.DEFAULT_WEIGHTS, null, 0, null,
                Schedule.Phase.NIGHT).scores().getOrDefault("mine_iron", 0.0);
        t("日程: DAY mine_iron ×1.25", Math.abs(dayMine - rawMine * 1.25) < 1e-9,
                "raw=" + rawMine + " day=" + dayMine);
        t("日程: NIGHT mine_iron ×0.5", Math.abs(nightMine - rawMine * 0.5) < 1e-9,
                "raw=" + rawMine + " night=" + nightMine);

        t("什么都够 -> idle", choose(good()).equals("idle"), choose(good()));

        // 低血 -> survive
        var lowHp = with(good(), 6, 20);
        t("血只剩 6 -> survive", choose(lowHp).equals("survive"), choose(lowHp));

        // 饿了但没吃的 -> get_food 或 survive
        var hungry = with(good(), 20, 8);
        String g2 = choose(hungry);
        t("饿但没吃的 -> 不是 idle", !g2.equals("idle"), g2);

        // 有木头没工作台 -> craft_table
        var noTable = new Goals.Feat(20, 20, 4, 0, 2, 999, 999, false, 15,
                0, 0, 0, 0, 0, -1, 0, 0, 0, 0, 0, 0, 70, 0, Map.of());
        t("有木头没工作台 -> craft_table", choose(noTable).equals("craft_table"), choose(noTable));

        // 有工作台没镐 -> craft_tools
        var noPick = new Goals.Feat(20, 20, 4, 4, 2, 999, 999, false, 15,
                1, 0, 0, 0, 0, -1, 1, 0, 0, 0, 0, 0, 70, 0, Map.of());
        t("有工作台没镐 -> craft_tools", choose(noPick).equals("craft_tools"), choose(noPick));

        // 有镐、圆石很少 -> gather_stone
        var lowStone = new Goals.Feat(20, 20, 8, 2, 2, 999, 999, false, 15,
                1, 0, 1, 1, 0, 90, 2, 2, 0, 8, 0, 0, 70, 0, Map.of());
        t("有镐但圆石只有 2 -> gather_stone", choose(lowStone).equals("gather_stone"), choose(lowStone));

        // 石镐齐、没铁锭 -> mine_iron
        var wantIron = new Goals.Feat(20, 20, 8, 20, 2, 999, 999, false, 15,
                1, 1, 1, 1, 1, 90, 2, 2, 0, 8, 0, 0, 70, 0, Map.of());
        t("有石镐没铁锭 -> mine_iron", choose(wantIron).equals("mine_iron"), choose(wantIron));

        // 铁锭够了 -> 不该再 mine_iron
        var ironOk = new Goals.Feat(20, 20, 8, 20, 2, 999, 999, false, 15,
                1, 1, 1, 1, 1, 90, 2, 2, 0, 8, 3, 0, 70, 0, Map.of());
        t("有 3 铁锭 -> 不再 mine_iron", !choose(ironOk).equals("mine_iron"), choose(ironOk));

        // 没石镐 -> 不该 mine_iron
        var noStone = new Goals.Feat(20, 20, 8, 20, 2, 999, 999, false, 15,
                1, 1, 1, 1, 0, 90, 2, 2, 0, 8, 0, 0, 70, 0, Map.of());
        t("没石镐 -> 不 mine_iron", !choose(noStone).equals("mine_iron"), choose(noStone));

        // ② 已经工作台了，滞后不能把它抬回来
        var haveTable = good();
        var ch = Goals.chooseGoal(haveTable, Goals.DEFAULT_WEIGHTS, "craft_table", 0.15, null);
        t("滞后不把归零目标抬回来", !ch.goal().equals("craft_table"), ch.goal());

        // 退避：屏蔽当前目标后应换一个
        var blocked = Set.of("gather_wood");
        var fWood = new Goals.Feat(20, 20, 0, 0, 2, 999, 999, false, 15,
                0, 0, 0, 0, 0, -1, 0, 0, 0, 0, 0, 0, 70, 0, Map.of());
        var ch2 = Goals.chooseGoal(fWood, Goals.DEFAULT_WEIGHTS, null, 0.15, blocked);
        t("屏蔽 gather_wood 后不再选它", !ch2.goal().equals("gather_wood"), ch2.goal());

        // ① 前置相乘：石头够了不该还想挖
        var stoneFull = new Goals.Feat(20, 20, 8, 40, 2, 999, 999, false, 15,
                1, 1, 1, 1, 1, 90, 2, 2, 0, 8, 3, 0, 70, 0, Map.of());
        t("圆石 40 个 -> 不再 gather_stone", !choose(stoneFull).equals("gather_stone"), choose(stoneFull));

        System.out.println("\n  Goals: " + pass + " passed / " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static Goals.Feat with(Goals.Feat f, double hp, double food) {
        return new Goals.Feat(hp, food, f.logs(), f.cobble(), f.foodItems(),
                f.hostileDist(), f.playerDist(), f.isNight(), f.light(),
                f.table(), f.furnace(), f.pickaxe(), f.woodenPickaxe(), f.stonePickaxe(),
                f.toolWorstPercent(), f.planks(), f.sticks(), f.coal(), f.charcoal(),
                f.ironIngot(), f.baseDist(), f.y(), f.idleSecs(), f.failed());
    }

    private static String choose(Goals.Feat f) {
        return Goals.chooseGoal(f).goal();
    }

    private static void t(String name, boolean cond, String detail) {
        if (cond) pass++;
        else {
            fail++;
            System.out.println("    FAIL " + name + "  (got " + detail + ")");
        }
    }

    private GoalsTest() {}
}
