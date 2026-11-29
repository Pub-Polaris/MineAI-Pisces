package com.dshmc.brain;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 共享词汇表（单一来源）。
 *
 * 为什么要有它：`KEY_ITEMS`、`HOSTILE` 这类名词以前在多处各定义一份，
 * 改一处忘另一处时**不报错**，只是行为慢慢变怪。所以：
 * **凡是两个以上模块都要用到的名词，只能在这里定义一次。**
 *
 * 移植自 brain2/vocab.mjs，内容逐项照搬 —— 顺序即特征向量顺序，改顺序 = 换 schema。
 */
public final class Vocab {

    /** 关键物品白名单（顺序即特征向量里的顺序；改顺序 = 换 schema） */
    public static final List<String> KEY_ITEMS = List.of(
            "oak_log", "birch_log", "spruce_log", "jungle_log", "acacia_log", "dark_oak_log",
            "oak_planks", "birch_planks", "spruce_planks", "stick",
            "cobblestone", "stone", "coal", "charcoal", "iron_ingot", "torch",
            "crafting_table", "furnace", "chest", "bed",
            "wooden_pickaxe", "stone_pickaxe", "iron_pickaxe", "diamond_pickaxe",
            "wooden_sword", "stone_sword", "iron_sword",
            "bread", "cooked_beef", "cooked_chicken", "apple", "carrot", "potato");

    /** 工具等级 */
    public static final List<String> TOOL_TIERS = List.of("wooden", "stone", "iron", "diamond");

    /** 敌对生物 */
    public static final Set<String> HOSTILE = Set.of(
            "zombie", "skeleton", "creeper", "spider", "cave_spider", "enderman", "witch",
            "drowned", "husk", "stray", "pillager", "vindicator", "ravager", "slime",
            "magma_cube", "phantom", "silverfish", "blaze", "ghast", "wither_skeleton");

    /** 原木（含 1.12 的 log / 1.13+ 的 xxx_log） */
    public static final Pattern LOG_RE = Pattern.compile("(_log$|^log$|_wood$|^wood$)");

    /** 石类方块 */
    public static final Pattern STONE_RE =
            Pattern.compile("^(stone|cobblestone|deepslate|andesite|diorite|granite|tuff|calcite)$");

    /** 永远不碰的方块 */
    public static final Set<String> NEVER_DIG =
            Set.of("lava", "flowing_lava", "fire", "bedrock", "water", "flowing_water");

    private Vocab() {}

    /** 去掉 `minecraft:` 前缀（mod 上报的 id 都带前缀，内部一律用裸名） */
    public static String bare(String id) {
        if (id == null) return "";
        return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
    }

    /** 是不是原木 */
    public static boolean isLog(String bareName) {
        return LOG_RE.matcher(bareName).find();
    }

    /** 是不是石类 */
    public static boolean isStone(String bareName) {
        return STONE_RE.matcher(bareName).matches();
    }

    /** 是不是敌对生物 */
    public static boolean isHostile(String bareName) {
        return HOSTILE.contains(bareName);
    }
}
