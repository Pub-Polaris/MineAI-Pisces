package com.dshmc.brain;

import com.dshmc.server.ServerActions;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把服务端的活世界读成一份不可变的 {@link Feature}。
 *
 * 和客户端版 state-encoder 的区别：这里**不做序列化**，直接读 ServerLevel，
 * 省掉 JSON 往返和延迟。读的东西也全得多（我们自己就是服务端）。
 *
 * 🔴 只在服务端主线程调用。所有 getBlockState / getEntities 都必须在这里做完，
 *    决策机拿到的必须是死数据。
 */
public final class Snapshot {

    /** 附近找怪/找玩家的半径 */
    private static final double NEAR_RADIUS = 24;

    private Snapshot() {}

    /**
     * 读世界。
     *
     * @param idleSecs 距离上次"干了件正事"过去多少秒（由 BrainRunner 维护）
     * @param failed   各目标连续失败次数（由 BrainRunner 维护）
     */
    public static Feature read(ServerPlayer p, double idleSecs, Map<String, Integer> failed) {
        if (p == null) return Feature.defaults();
        ServerLevel level = (ServerLevel) p.level();
        BlockPos feet = p.blockPosition();

        // ── 环境 ──
        String below = ServerActions.idAt(level, feet.below());
        boolean inWater = p.isInWater();
        boolean night = level.isNight();
        // 客户端拿不到光照时用 -1 让决策层按 isNight 兜底；服务端能直接读
        double light = level.getMaxLocalRawBrightness(feet);

        // ── 背包计数（只数白名单里的，够决策用） ──
        Map<String, Integer> counts = new LinkedHashMap<>();
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(st.getItem()).getPath();
            counts.merge(id, st.getCount(), Integer::sum);
        }
        int logs = 0;
        for (var e : counts.entrySet()) {
            if (e.getKey().endsWith("_log")) logs += e.getValue();
        }
        int foodItems = 0;
        for (String f : new String[]{"bread", "cooked_beef", "cooked_chicken", "cooked_porkchop",
                "cooked_mutton", "apple", "carrot", "potato", "beef", "chicken", "porkchop",
                "mutton", "rotten_flesh", "cod", "salmon"}) {
            foodItems += counts.getOrDefault(f, 0);
        }

        // ── 威胁 / 玩家 ──
        double hostileDist = nearestMonsterDist(p, level);
        double playerDist = 999;
        String playerName = null;
        for (ServerPlayer other : level.getServer().getPlayerList().getPlayers()) {
            if (other == p) continue;
            double d = Math.sqrt(other.distanceToSqr(p));
            if (d < playerDist) {
                playerDist = d;
                playerName = other.getGameProfile().getName();
            }
        }

        // ── 基地：先用世界出生点；以后接 WorldMemory ──
        BlockPos spawn = level.getSharedSpawnPos();
        double baseX = spawn.getX() + 0.5;
        double baseZ = spawn.getZ() + 0.5;
        double baseDist = Math.sqrt(p.distanceToSqr(baseX, p.getY(), baseZ));

        // ── 工具耐久 ──
        double worst = -1;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty() || !st.isDamageableItem()) continue;
            double pct = 100.0 * (st.getMaxDamage() - st.getDamageValue()) / st.getMaxDamage();
            if (worst < 0 || pct < worst) worst = pct;
        }

        return new Feature(
                p.getY(), inWater, below,
                p.getHealth(), p.getFoodData().getFoodLevel(),
                hostileDist,
                foodItems, logs, counts.getOrDefault("cobblestone", 0),
                counts.getOrDefault("crafting_table", 0),
                counts.getOrDefault("furnace", 0),
                pickCount(counts), counts.getOrDefault("wooden_pickaxe", 0),
                counts.getOrDefault("stone_pickaxe", 0),
                worst,
                counts.getOrDefault("oak_planks", 0) + counts.getOrDefault("birch_planks", 0)
                        + counts.getOrDefault("spruce_planks", 0),
                counts.getOrDefault("stick", 0),
                counts.getOrDefault("coal", 0), counts.getOrDefault("charcoal", 0),
                counts.getOrDefault("iron_ingot", 0),
                night, light,
                playerDist, playerName,
                baseX, baseZ, baseDist,
                idleSecs, failed);
    }

    /** 任何镐都算"有镐" */
    private static int pickCount(Map<String, Integer> c) {
        return c.getOrDefault("wooden_pickaxe", 0) + c.getOrDefault("stone_pickaxe", 0)
                + c.getOrDefault("iron_pickaxe", 0) + c.getOrDefault("diamond_pickaxe", 0);
    }

    /** 最近的怪距离（没有就 999） */
    private static double nearestMonsterDist(ServerPlayer p, ServerLevel level) {
        AABB box = p.getBoundingBox().inflate(NEAR_RADIUS);
        double best = 999;
        for (Entity e : level.getEntities(p, box)) {
            if (!(e instanceof Monster) && !(e instanceof Mob && Vocab.isHostile(
                    net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE
                            .getKey(e.getType()).getPath()))) {
                continue;
            }
            double d = Math.sqrt(e.distanceToSqr(p));
            if (d < best) best = d;
        }
        return best;
    }
}
