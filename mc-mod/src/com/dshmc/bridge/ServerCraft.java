package com.dshmc.bridge;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeType;

/**
 * 服务端权威合成。
 *
 * 为什么不在客户端走配方书（handlePlaceRecipe）：
 *   实测客户端发出去的摆料包**不生效**（合成格子始终为空，物品进不了背包）。
 *   而我们本来就装了服务端 mod —— 服务端做合成是权威的、无 GUI 依赖、100% 可验证。
 *
 * 做法：按配方的 ingredient 列表逐项从背包扣材料，再把成品塞回背包。
 * 只在**服务端线程**执行（调用方负责 server.execute）。
 */
public final class ServerCraft {

    private ServerCraft() {}

    /**
     * 带**依赖链**的合成：先做中间产物（原木 → 木板 → 木棍），再做目标。
     *
     * 🔴 为什么必须有：`craft()` 只会按配方直接扣材料。决策机选 `craft_table` 时
     *    她可能只有 1 个原木、0 块木板 —— 配方找木板找不到，于是每 500ms 报一次
     *    「所有配方都缺材料」，目标永远做不成（实测 MCS 上刷了 8 次）。
     *    真正该发生的是：原木 → 4 木板 → 工作台。
     *
     * 依赖表在 `brain/Plan.java`（纯 Java、可离线单测），这里只负责把
     * 「步骤 + 次数」按**从底层到顶层**的顺序交给 `craft()`。
     *
     * @return 目标物品实际增加的数量
     */
    public static int craftWithDeps(MinecraftServer server, ServerPlayer player, String bareItem, int times) {
        if (server == null || player == null || bareItem == null || times <= 0) return 0;
        com.dshmc.brain.Plan.WithResult plan;
        try {
            Map<String, Integer> inv = inventoryForPlan(player);
            // 🔴 这是"再做 n 个"，背包里已经有的目标物品不能当材料用。
            //    不摘掉的话：她已经有 1 个工作台时，Plan 会把这 1 个当成材料
            //    "消耗掉"→ 步骤为空 → made=0（实测自检 craft-chain 就挂了）。
            inv.remove(bareItem);
            plan = com.dshmc.brain.Plan.planWith(bareItem, times, inv);
        } catch (Throwable t) {
            Log.warn("[CRAFT] 规划失败：" + t);
            return 0;
        }
        if (!plan.feasible()) {
            Log.warn("[CRAFT] 材料不够：" + bareItem + " x" + times
                    + " 缺=" + plan.missing() + " 缺原料=" + plan.blockers());
            return 0;
        }
        // steps 是"目标→中间产物"的插入顺序；**不能盲目反转**：
        // 依赖在表里的插入顺序不保证可逆（实测 wooden_pickaxe 反转后先做 stick，
        // 而 stick 要木板 → 每轮 craft-failed）。按依赖关系做拓扑排序。
        java.util.List<String> order = topoOrder(plan.steps());
        int before = countAbstract(player, bareItem);
        for (String step : order) {
            int n = plan.steps().getOrDefault(step, 0);
            if (n <= 0 || !com.dshmc.brain.Plan.RECIPES.containsKey(step)) continue;
            String concrete = concreteId(step, player);
            int made = craft(server, player, "minecraft:" + concrete, n);
            Log.info("[CRAFT] 步骤 " + step + "→" + concrete + " x" + n + " made=" + made
                    + " | 背包=" + summarize(player));
            if (made <= 0 && !step.equals(bareItem)) {
                Log.warn("[CRAFT] 步骤失败，停止：" + step);
                break;
            }
        }
        int after = countAbstract(player, bareItem);
        Log.info("[CRAFT] 完成 " + bareItem + " x" + times + "：" + before + " → " + after);
        return after - before;
    }

    /** 背包 → Plan 的抽象物品表：任意木板统一叫 planks，任意原木统一叫 oak_log */
    private static Map<String, Integer> inventoryForPlan(ServerPlayer player) {
        Map<String, Integer> out = new LinkedHashMap<>();
        var inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
            if (id.endsWith("_planks")) out.merge("planks", st.getCount(), Integer::sum);
            else if (id.endsWith("_wool")) out.merge("wool", st.getCount(), Integer::sum);
            else if (id.endsWith("_log")) out.merge("oak_log", st.getCount(), Integer::sum);
            else out.merge(id, st.getCount(), Integer::sum);
        }
        return out;
    }

    /**
     * 步骤的依赖拓扑序：被依赖的先做。
     *
     * 依赖 = 某步骤配方里出现的、且本身也在 steps 里的材料。
     */
    private static java.util.List<String> topoOrder(Map<String, Integer> steps) {
        java.util.List<String> order = new java.util.ArrayList<>();
        java.util.Set<String> remaining = new java.util.LinkedHashSet<>(steps.keySet());
        while (!remaining.isEmpty()) {
            String pick = null;
            for (String step : remaining) {
                boolean ready = true;
                Map<String, Integer> recipe = com.dshmc.brain.Plan.RECIPES.get(step);
                if (recipe != null) {
                    for (String mat : recipe.keySet()) {
                        if (com.dshmc.brain.Plan.YIELD.equals(mat)) continue;
                        if (remaining.contains(mat) && !mat.equals(step)) {
                            ready = false;
                            break;
                        }
                    }
                }
                if (ready) {
                    pick = step;
                    break;
                }
            }
            if (pick == null) {
                // 有环/数据异常：退回插入序，避免死循环
                order.addAll(remaining);
                break;
            }
            order.add(pick);
            remaining.remove(pick);
        }
        return order;
    }

    /**
     * 抽象名 → 具体物品：planks 要挑一种她**真的有足够原木**的那种木板。
     *
     * 以前取"背包里第一根原木"对应的木板：oak_log 只有 1 根、acacia_log 有 9 根时
     * 仍选 oak_planks，第二块木板就 craft-failed（语料里 craft_tools 12 次全败的根因之一）。
     */
    private static String concreteId(String planItem, ServerPlayer player) {
        if (planItem.equals("bed")) {
            // 床按现有羊毛颜色选：red_wool → red_bed；没有就 white_bed
            var invB = player.getInventory();
            for (int i = 0; i < invB.getContainerSize(); i++) {
                ItemStack st = invB.getItem(i);
                if (st.isEmpty()) continue;
                String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
                if (id.endsWith("_wool")) {
                    String bed = id.substring(0, id.length() - "_wool".length()) + "_bed";
                    if (itemExists(bed)) return bed;
                }
            }
            return "white_bed";
        }
        if (!planItem.equals("planks")) return planItem;
        var inv = player.getInventory();
        String best = null;
        int bestCount = -1;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
            if (id.endsWith("_planks")) {
                int n = 0;
                for (int j = 0; j < inv.getContainerSize(); j++) {
                    ItemStack s2 = inv.getItem(j);
                    if (s2.isEmpty()) continue;
                    if (BuiltInRegistries.ITEM.getKey(s2.getItem()).getPath().equals(id)) {
                        n += s2.getCount();
                    }
                }
                if (n > bestCount) {
                    bestCount = n;
                    best = id;
                }
                continue;
            }
            if (id.endsWith("_log")) {
                String wood = id.substring(0, id.length() - "_log".length());
                String candidate = wood + "_planks";
                if (!itemExists(candidate)) continue;
                int n = countBare(player, id);
                if (n > bestCount) {
                    bestCount = n;
                    best = candidate;
                }
            }
        }
        return best != null ? best : "oak_planks";
    }

    private static boolean itemExists(String bareId) {
        try {
            return BuiltInRegistries.ITEM.get(
                    net.minecraft.resources.ResourceLocation.parse("minecraft:" + bareId))
                    != net.minecraft.world.item.Items.AIR;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 抽象物品计数：床按 *_bed 后缀数（具体颜色不同） */
    private static int countAbstract(ServerPlayer p, String bareItem) {
        if ("bed".equals(bareItem)) return com.dshmc.server.ServerInteract.countItemEnding(p, "_bed");
        return countBare(p, bareItem);
    }

    /** 数背包里某个裸名物品有多少 */
    private static int countBare(ServerPlayer player, String bareName) {
        var inv = player.getInventory();
        int n = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            if (BuiltInRegistries.ITEM.getKey(st.getItem()).getPath().equals(bareName)) n += st.getCount();
        }
        return n;
    }

    /**
     * 尝试合成 times 次。
     *
     * @return 实际成功合成的次数
     */
    public static int craft(MinecraftServer server, ServerPlayer player, String itemId, int times) {
        if (server == null || player == null || itemId == null || times <= 0) return 0;

        SimpleItem target;
        try {
            target = new SimpleItem(BuiltInRegistries.ITEM.get(
                    ResourceLocation.parse(itemId.contains(":") ? itemId : "minecraft:" + itemId)));
        } catch (Throwable t) {
            return 0;
        }
        if (target.item() == null || target.item() == net.minecraft.world.item.Items.AIR) return 0;

        // 收集**所有**能产出这个物品的配方
        java.util.List<RecipeHolder<CraftingRecipe>> candidates = new java.util.ArrayList<>();
        for (RecipeHolder<CraftingRecipe> h : server.getRecipeManager()
                .getAllRecipesFor(RecipeType.CRAFTING)) {
            try {
                if (h.value().getResultItem(server.registryAccess()).getItem() == target.item()) {
                    candidates.add(h);
                }
            } catch (Throwable ignored) {
            }
        }
        if (candidates.isEmpty()) {
            Log.warn("找不到能产出 " + itemId + " 的配方");
            return 0;
        }

        // 🔴 同一产物可能有多个配方（例：stick 既能用木板也能用竹子）。
        //    以前直接取第一个 → 撞上 stick_from_bamboo_item → 材料永远找不到 → 一直失败。
        //    现在逐个试，用第一个材料真够的配方。
        for (RecipeHolder<CraftingRecipe> h : candidates) {
            CraftingRecipe recipe = h.value();
            int done = 0;
            for (int t = 0; t < times; t++) {
                String why = craftOnce(server, player, recipe);
                if (why != null) {
                    if (t == 0) Log.info("配方 " + h.id() + " 不可用：" + why);
                    break;
                }
                done++;
            }
            if (done > 0) {
                Log.info("用配方 " + h.id() + " 合成 " + itemId + " ×" + done
                        + " | 背包=" + summarize(player));
                return done;
            }
        }
        Log.warn("所有配方都缺材料：" + itemId + " | 背包=" + summarize(player));
        return 0;
    }

    /** 把背包内容压成一行，便于排查 */
    private static String summarize(ServerPlayer player) {
        StringBuilder sb = new StringBuilder();
        var inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(i).append(':')
                    .append(BuiltInRegistries.ITEM.getKey(st.getItem()).getPath())
                    .append('x').append(st.getCount());
        }
        return sb.length() == 0 ? "(空)" : sb.toString();
    }

    /** 合成一次：先规划要扣哪些槽，再一次性扣，最后给成品。失败时返回原因。 */
    private static String craftOnce(MinecraftServer server, ServerPlayer player, CraftingRecipe recipe) {
        List<Ingredient> ings = recipe.getIngredients();
        var inv = player.getInventory();
        int size = inv.getContainerSize();

        if (ings.isEmpty()) return "配方没有 ingredient（可能不是普通配方）";

        // 规划：每个 ingredient 占一个"扣减名额"，同一格子可被多次占用（只要还有余量）
        int[] take = new int[size];
        Set<Integer> touched = new HashSet<>();
        int idx = 0;
        for (Ingredient ing : ings) {
            idx++;
            if (ing.isEmpty()) continue;
            int slot = -1;
            for (int i = 0; i < size; i++) {
                ItemStack st = inv.getItem(i);
                if (st.isEmpty()) continue;
                if (!ing.test(st)) continue;
                if (st.getCount() - take[i] <= 0) continue;
                slot = i;
                break;
            }
            if (slot < 0) {
                return "第 " + idx + " 个材料找不到（ing.getItems().length=" + ing.getItems().length + "）";
            }
            take[slot]++;
            touched.add(slot);
        }

        // 扣材料
        for (int slot : touched) {
            int n = take[slot];
            ItemStack st = inv.getItem(slot);
            if (n >= st.getCount()) inv.setItem(slot, ItemStack.EMPTY);
            else st.shrink(n);
        }

        // 给成品
        ItemStack result;
        try {
            result = recipe.getResultItem(server.registryAccess()).copy();
        } catch (Throwable t) {
            return "取结果失败: " + t;
        }
        if (result.isEmpty()) return "配方结果是空的";
        if (!inv.add(result)) {
            // 背包满了就掉在地上，别把东西吞掉
            player.drop(result, false);
        }
        return null;
    }

    /** 简单的 item 包装，避免在方法体里反复写全限定名 */
    private record SimpleItem(Item item) {}
}
