package com.dshmc.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.HashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 把客户端能看到的世界状态打成 JSON。
 * 全部在主线程调用（BridgeClient.tick 里），不要从 WS 回调线程直接调。
 */
public final class StateProvider {

    private StateProvider() {}

    /** 附近方块采样的半径（格） */
    private static long lastScanAt = 0;
    private static final int H_RADIUS = 6;
    private static final int V_RADIUS = 3;

    public static JsonObject snapshot() {
        // 🔴 客户端半边关掉时，即使被误调也只返回空壳 —— 一次方块都不读
        if (!Config.CLIENT_BOT) {
            JsonObject empty = new JsonObject();
            empty.addProperty("inWorld", false);
            empty.addProperty("disabled", true);
            return empty;
        }
        JsonObject out = new JsonObject();
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        ClientLevel level = mc.level;

        if (p == null || level == null) {
            out.addProperty("inWorld", false);
            return out;
        }
        out.addProperty("inWorld", true);

        // ── 玩家本体 ──
        JsonObject me = new JsonObject();
        me.addProperty("name", p.getName().getString());
        me.addProperty("x", round(p.getX()));
        me.addProperty("y", round(p.getY()));
        me.addProperty("z", round(p.getZ()));
        me.addProperty("yaw", round(p.getYRot()));
        me.addProperty("pitch", round(p.getXRot()));
        me.addProperty("health", round(p.getHealth()));
        me.addProperty("maxHealth", round(p.getMaxHealth()));
        me.addProperty("food", p.getFoodData().getFoodLevel());
        me.addProperty("onGround", p.onGround());
        me.addProperty("inWater", p.isInWater());
        me.addProperty("onFire", p.isOnFire());
        me.addProperty("sneaking", p.isShiftKeyDown());
        me.addProperty("sprinting", p.isSprinting());
        me.addProperty("gameMode", mc.gameMode == null ? "?" : String.valueOf(mc.gameMode.getPlayerMode()));
        out.add("player", me);

        out.addProperty("dimension", level.dimension().location().toString());

        // ── 真正的"家" ──
        // 🔴 以前插件把"第一次看到客户端的位置"当作家，然后夜里往那儿走 ——
        //    结果玩家手动把角色挪走后，重启还会被拽回原来的坑。
        //    家的语义应该是：睡过的床（重生点）→ 没有就世界出生点。
        // 客户端只知道世界出生点（床的重生点是服务端数据，客户端拿不到）。
        // 所以"家" = 世界出生点。玩家想换家就自己在游戏里改出生点。
        try {
            JsonObject homeJson = new JsonObject();
            BlockPos spawn = level.getSharedSpawnPos();
            homeJson.addProperty("x", spawn.getX() + 0.5);
            homeJson.addProperty("y", spawn.getY());
            homeJson.addProperty("z", spawn.getZ() + 0.5);
            homeJson.addProperty("source", "worldSpawn");
            out.add("home", homeJson);
        } catch (Throwable ignored) {
        }
        out.addProperty("dayTime", level.getDayTime());
        out.addProperty("isRaining", level.isRaining());

        // ── 背包 ──
        JsonArray inv = new JsonArray();
        var playerInv = p.getInventory();
        for (int i = 0; i < playerInv.getContainerSize(); i++) {
            ItemStack s = playerInv.getItem(i);
            if (s.isEmpty()) continue;
            JsonObject o = new JsonObject();
            o.addProperty("slot", i);
            o.addProperty("item", BuiltInRegistries.ITEM.getKey(s.getItem()).toString());
            o.addProperty("count", s.getCount());
            inv.add(o);
        }
        out.add("inventory", inv);

        // ── 打开的容器 GUI（服务器弹的铁砧/箱子等）──
        out.add("menu", menuToJson(p.containerMenu, p));

        // ── 附近方块（按类型计数 + 关心类型的最近距离）──
        BlockPos base = p.blockPosition();
        Map<String, Integer> counts = new HashMap<>();
        // 🔴 方块扫描很贵（6x3x6 立方体 ≈ 1700 次 getBlockState），1 秒最多做一次。
        //    以前是 5Hz 全量扫，渲染线程上约 13000 次/秒 —— 这就是卡顿的主因。
        long nowMs = System.currentTimeMillis();
        boolean doScan = nowMs - lastScanAt > 1000;
        if (doScan) lastScanAt = nowMs;
        int scanned = 0;
        // near：给状态编码器算「最近可达资源」用的列表。
        // 只收关心的类型（木头/石头/矿/水/岩浆），否则几千个方块全传上去太重。
        Map<String, Object[]> bestPerType = new HashMap<>();
        for (BlockPos pos : BlockPos.betweenClosed(
                base.offset(-H_RADIUS, -V_RADIUS, -H_RADIUS),
                base.offset(H_RADIUS, V_RADIUS, H_RADIUS))) {
            if (!doScan) break; // 节流窗口内直接跳出，一次 getBlockState 都不做
            BlockState bs = level.getBlockState(pos);
            if (bs.isAir()) continue;
            scanned++;
            String id = BuiltInRegistries.BLOCK.getKey(bs.getBlock()).toString();
            counts.merge(id, 1, Integer::sum);
            String path = id.replace("minecraft:", "");
            boolean want = path.endsWith("_log") || path.equals("log")
                    || path.endsWith("_planks")
                    || path.equals("stone") || path.equals("cobblestone") || path.equals("deepslate")
                    || path.equals("andesite") || path.equals("diorite") || path.equals("granite")
                    || path.equals("tuff") || path.equals("calcite")
                    || path.endsWith("_ore")
                    || path.equals("water") || path.equals("lava")
                    || path.equals("crafting_table") || path.equals("furnace");
            if (!want) continue;
            double d = Math.sqrt(pos.distSqr(base));
            // 🔴 每种方块只留**最近的那一个**。
            //    按"最近 60 个"来留的话，玩家站在水里时 60 条全是 water，
            //    木头/石头永远挤不进来，reach 特征还是废的。
            Object[] prev = bestPerType.get(id);
            if (prev == null || d < (Double) prev[0]) bestPerType.put(id, new Object[]{d, pos.immutable()});
        }
        JsonArray near = new JsonArray();
        bestPerType.entrySet().stream()
                .sorted((a, b) -> Double.compare((Double) a.getValue()[0], (Double) b.getValue()[0]))
                .forEach(e -> {
                    JsonObject o = new JsonObject();
                    o.addProperty("id", e.getKey());
                    o.addProperty("d", round((Double) e.getValue()[0]));
                    // 带上坐标：插件要找"附近的工作台"去打开，光有距离没用
                    BlockPos bp = (BlockPos) e.getValue()[1];
                    o.addProperty("x", bp.getX());
                    o.addProperty("y", bp.getY());
                    o.addProperty("z", bp.getZ());
                    near.add(o);
                });
        JsonArray blocks = new JsonArray();
        counts.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .limit(40)
                .forEach(e -> {
                    JsonObject o = new JsonObject();
                    o.addProperty("id", e.getKey());
                    o.addProperty("count", e.getValue());
                    blocks.add(o);
                });
        JsonObject blockInfo = new JsonObject();
        blockInfo.addProperty("scanned", scanned);
        blockInfo.add("top", blocks);
        blockInfo.add("near", near);
        // 脚下方块 + 头顶方块（判断站哪、会不会闷）
        BlockState below = level.getBlockState(base.below());
        blockInfo.addProperty("below", BuiltInRegistries.BLOCK.getKey(below.getBlock()).toString());
        BlockState head = level.getBlockState(base.above());
        blockInfo.addProperty("above", BuiltInRegistries.BLOCK.getKey(head.getBlock()).toString());
        out.add("blocks", blockInfo);

        // ── 附近实体 ──
        JsonArray ents = new JsonArray();
        for (Entity e : level.entitiesForRendering()) {
            if (e == p) continue;
            double d = e.distanceTo(p);
            if (d > 32) continue;
            JsonObject o = new JsonObject();
            o.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString());
            o.addProperty("dist", round(d));
            o.addProperty("x", round(e.getX()));
            o.addProperty("y", round(e.getY()));
            o.addProperty("z", round(e.getZ()));
            if (e instanceof Player other) {
                o.addProperty("player", other.getName().getString());
            }
            ents.add(o);
            if (ents.size() >= 30) break;
        }
        out.add("entities", ents);

        // ── 工具耐久 ──
        // 🔴 为什么要暴露：木镐只有 59 点耐久，挖 24 个石头就断。
        //    断了之后不能挖、不能做工具、没木头 —— 完全死锁。
        //    决策层需要提前知道"镐子快坏了"，才能在做得到的时候先做备份。
        try {
            JsonArray tools = new JsonArray();
            var pinv = p.getInventory();
            int worst = -1;
            for (int i = 0; i < 9; i++) {
                ItemStack s = pinv.getItem(i);
                if (s.isEmpty() || !s.isDamageableItem()) continue;
                int max = s.getMaxDamage();
                int left = max - s.getDamageValue();
                JsonObject o = new JsonObject();
                o.addProperty("slot", i);
                o.addProperty("item", BuiltInRegistries.ITEM.getKey(s.getItem())
                        .toString().replace("minecraft:", ""));
                o.addProperty("left", left);
                o.addProperty("max", max);
                tools.add(o);
                int ratio = max > 0 ? (left * 100 / max) : 100;
                if (worst < 0 || ratio < worst) worst = ratio;
            }
            JsonObject ti = new JsonObject();
            ti.add("tools", tools);
            ti.addProperty("worstPercent", worst);
            out.add("toolInfo", ti);
        } catch (Throwable ignored) {
        }

        // ── 其他玩家 ──
        JsonArray players = new JsonArray();
        if (level.players() != null) {
            for (Player other : level.players()) {
                if (other == p) continue;
                JsonObject o = new JsonObject();
                o.addProperty("name", other.getName().getString());
                o.addProperty("dist", round(other.distanceTo(p)));
                o.addProperty("x", round(other.getX()));
                o.addProperty("y", round(other.getY()));
                o.addProperty("z", round(other.getZ()));
                players.add(o);
            }
        }
        out.add("players", players);

        // ── 最近听到的聊天（客户端侧，远程服也能收到）──
        // 只要最近 2 分钟的，否则状态包会越来越大。
out.add("chat", ChatHook.recent(System.currentTimeMillis() - 120_000L));
        // 挖掘作业状态：插件据此判断"她是还在挖，还是已经没目标了"
        out.add("mineJob", CommandExecutor.mineJobJson());

        return out;
    }

    public static JsonObject menu() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        JsonObject out = new JsonObject();
        if (p == null) {
            out.addProperty("inWorld", false);
            return out;
        }
        out.addProperty("inWorld", true);
        out.add("menu", menuToJson(p.containerMenu, p));
        return out;
    }

    /** 把容器菜单打成 JSON；玩家自己背包的菜单标成 isPlayerInventory=true。 */
    private static JsonObject menuToJson(AbstractContainerMenu m, LocalPlayer p) {
        JsonObject out = new JsonObject();
        if (m == null) {
            out.addProperty("open", false);
            return out;
        }
        boolean isPlayerInv = (m == p.inventoryMenu);
        out.addProperty("open", !isPlayerInv);
        out.addProperty("kind", m.getClass().getSimpleName());
        out.addProperty("slotCount", m.slots.size());
        JsonArray slots = new JsonArray();
        for (int i = 0; i < m.slots.size(); i++) {
            ItemStack s = m.slots.get(i).getItem();
            JsonObject o = new JsonObject();
            o.addProperty("i", i);
            if (!s.isEmpty()) {
                o.addProperty("item", BuiltInRegistries.ITEM.getKey(s.getItem()).toString());
                o.addProperty("count", s.getCount());
                // 一律带显示名：铁砧 GUI 注册时密码就藏在物品名里，必须能读到
                o.addProperty("name", s.getHoverName().getString());
            }
            slots.add(o);
        }
        out.add("slots", slots);
        return out;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}