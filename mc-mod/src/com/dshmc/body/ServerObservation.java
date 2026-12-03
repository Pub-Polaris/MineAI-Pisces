package com.dshmc.body;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把服务端的活玩家读成 Body Contract 的 {@link BodyContract.Observation}。
 *
 * 只在服务端主线程调用（同 {@code Snapshot} 的约束）；读到的都是死数据。
 * 单 Sakura（{@link ServerFakeBody}）和蜂群玩家（{@code SwarmAgentBody}）共用。
 */
public final class ServerObservation {

    /** 同 JS 默认视野：16 格内的实体进观察（最多 32 个）。 */
    private static final double ENTITY_RADIUS = 16.0;
    private static final int MAX_ENTITIES = 32;

    private ServerObservation() {
    }

    public static BodyContract.Observation read(ServerPlayer p, String bodyName, List<String> capabilities) {
        if (p == null || p.level() == null) return null;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos feet = p.blockPosition();
        long dayTime = level.getDayTime();
        double light = level.getMaxLocalRawBrightness(feet);

        BodyContract.Self self = new BodyContract.Self(
                p.getGameProfile().getName(),
                p.getHealth(),
                p.getFoodData().getFoodLevel(),
                BodyContract.pos(p.getX(), p.getY(), p.getZ()),
                idAt(level, feet.below()),
                light,
                p.isInWater(),
                p.onGround());

        BodyContract.World world = new BodyContract.World(
                dayTime,
                isNight(dayTime),
                level.dimension().location().toString(),
                light);

        return new BodyContract.Observation(
                bodyName,
                self,
                world,
                inventoryOf(p),
                entitiesNear(p, level),
                new ArrayList<>(),
                capabilities == null ? List.of() : capabilities,
                System.currentTimeMillis());
    }

    /** dayTime → 是否黑夜。🔴 不用 level.isNight()（依赖 skyDarken 缓存，同 tick setDayTime 后读不到）。 */
    public static boolean isNight(long dayTime) {
        long t = Math.floorMod(dayTime, 24000L);
        return t >= 13000L && t < 23000L;
    }

    /** 背包计数（物品裸 id → 数量，按容器顺序）。 */
    public static Map<String, Integer> inventoryOf(ServerPlayer p) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
            counts.merge(id, st.getCount(), Integer::sum);
        }
        return counts;
    }

    /** 附近实体（按距离从近到远，最多 {@value #MAX_ENTITIES} 个）。 */
    public static List<BodyContract.EntityView> entitiesNear(ServerPlayer p, ServerLevel level) {
        List<Entity> raw = level.getEntities(p, p.getBoundingBox().inflate(ENTITY_RADIUS),
                e -> e != p && e.isAlive());
        raw.sort(Comparator.comparingDouble(e -> e.distanceToSqr(p)));
        List<BodyContract.EntityView> out = new ArrayList<>();
        for (Entity e : raw) {
            if (out.size() >= MAX_ENTITIES) break;
            double hp = -1;
            if (e instanceof LivingEntity le && !le.isDeadOrDying()) {
                hp = le.getHealth();
            }
            out.add(new BodyContract.EntityView(
                    e.getId(),
                    BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath(),
                    e.getName().getString(),
                    BodyContract.pos(e.getX(), e.getY(), e.getZ()),
                    Math.sqrt(e.distanceToSqr(p)),
                    hp));
        }
        return out;
    }

    /** 方块裸 id（如 {@code grass_block}）。 */
    public static String idAt(net.minecraft.world.level.Level level, BlockPos pos) {
        try {
            var st = level.getBlockState(pos);
            return BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
        } catch (Throwable t) {
            return "unknown";
        }
    }
}
