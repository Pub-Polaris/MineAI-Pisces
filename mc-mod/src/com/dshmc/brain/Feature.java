package com.dshmc.brain;

import java.util.List;
import java.util.Map;

/**
 * 决策输入：世界特征的统一形状。
 *
 * 对应 JS 版 `encodeFeatures` / `encodeClientFeatures` 的输出形状。
 * 两套后端（客户端 / 服务端）共用同一份结构，所以反射与目标逻辑不用写两遍。
 */
public record Feature(
        /* 位置/环境 */ double y, boolean inWater, String below,
        /* 生存 */ double hp, double food,
        /* 威胁 */ double hostileDist,
        /* 背包 */ int foodItems, int logs, int cobble,
        int table, int furnace, int pickaxe, int woodenPickaxe, int stonePickaxe,
        double toolWorstPercent,
        int planks, int sticks, int coal, int charcoal, int ironIngot,
        /* 时间 */ boolean isNight, double light,
        /* 玩家 */ double playerDist, String playerName,
        /* 基地 */ double baseX, double baseZ, double baseDist,
        /* 其他 */ double idleSecs, Map<String, Integer> failed) {

    public static Feature defaults() {
        return new Feature(70, false, "air", 20, 20, 999,
                0, 0, 0, 0, 0, 0, 0, 0, -1, 0, 0, 0, 0, 0,
                false, -1, 999, null, 0, 0, 0, 0, Map.of());
    }

    /** 转成 Goals 需要的那份特征 */
    public Goals.Feat toGoalsFeat() {
        return new Goals.Feat(hp, food, logs, cobble, foodItems, hostileDist, playerDist,
                isNight, light, table, furnace, pickaxe, woodenPickaxe, stonePickaxe,
                toolWorstPercent, planks, sticks, coal, charcoal, ironIngot,
                baseDist, y, idleSecs, failed);
    }

    /** 便利：背包总数（调试/日志用） */
    public int totalItems() {
        return foodItems + logs + cobble + table + furnace + pickaxe + woodenPickaxe
                + stonePickaxe + planks + sticks + coal + charcoal + ironIngot;
    }

    /** 是否够得着某个动作 —— 给 Snapshot 构造用 */
    public static Feature copy(Feature f, double hp, double food) {
        return new Feature(f.y(), f.inWater(), f.below(), hp, food, f.hostileDist(),
                f.foodItems(), f.logs(), f.cobble(), f.table(), f.furnace(), f.pickaxe(),
                f.woodenPickaxe(), f.stonePickaxe(), f.toolWorstPercent(), f.planks(),
                f.sticks(), f.coal(), f.charcoal(), f.ironIngot(), f.isNight(), f.light(),
                f.playerDist(), f.playerName(), f.baseX(), f.baseZ(), f.baseDist(),
                f.idleSecs(), f.failed());
    }

    /** 所有字段名（调试用） */
    public static List<String> fields() {
        return List.of("y", "inWater", "below", "hp", "food", "hostileDist", "foodItems",
                "logs", "cobble", "table", "furnace", "pickaxe", "woodenPickaxe",
                "stonePickaxe", "toolWorstPercent", "planks", "sticks", "coal", "charcoal",
                "ironIngot", "isNight", "light", "playerDist", "playerName", "baseX",
                "baseZ", "baseDist", "idleSecs", "failed");
    }
    /** 序列化用：字段名 -> 值（供 Trace 落盘；纯函数，无 MC 依赖） */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("y", y);
        m.put("inWater", inWater);
        m.put("below", below);
        m.put("hp", hp);
        m.put("food", food);
        m.put("hostileDist", hostileDist);
        m.put("foodItems", foodItems);
        m.put("logs", logs);
        m.put("cobble", cobble);
        m.put("table", table);
        m.put("furnace", furnace);
        m.put("pickaxe", pickaxe);
        m.put("woodenPickaxe", woodenPickaxe);
        m.put("stonePickaxe", stonePickaxe);
        m.put("toolWorstPercent", toolWorstPercent);
        m.put("planks", planks);
        m.put("sticks", sticks);
        m.put("coal", coal);
        m.put("charcoal", charcoal);
        m.put("ironIngot", ironIngot);
        m.put("isNight", isNight);
        m.put("light", light);
        m.put("playerDist", playerDist);
        m.put("playerName", playerName);
        m.put("baseX", baseX);
        m.put("baseZ", baseZ);
        m.put("baseDist", baseDist);
        m.put("idleSecs", idleSecs);
        m.put("failed", failed);
        return m;
    }
}