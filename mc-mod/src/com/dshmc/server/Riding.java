package com.dshmc.server;

import com.dshmc.bridge.Log;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.Pig;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.phys.AABB;

/**
 * 骑乘（M1 P3.5）：骑动物/船走一段远路。
 *
 * 服务端没有真实客户端输入，所以每 tick 手动喂：
 *   · 坐骑（马/猪）：设置骑手的 `xxa/zza`（原版 AbstractHorse/Pig 的 travel 会读它）；
 *   · 船：`Boat.setInput(false,false,true,false)` + 朝向。
 * 到距离/超时就下坐骑并记录走了多远。
 *
 * 矿车不做（需要铁轨和红石）。
 */
public final class Riding {

    private Riding() {}

    private static final Riding INSTANCE = new Riding();

    public static Riding get() {
        return INSTANCE;
    }

    private boolean busy = false;
    private String kind = "horse";
    private BlockPos start = null;
    private int want = 16;
    private long startedAt = 0;
    private double traveled = 0;
    private String lastError = null;

    public boolean isBusy() { return busy; }
    public double statsDistance() { return traveled; }
    public String getKind() { return kind; }

    public String status() {
        if (!busy) return "空闲" + (lastError == null ? "" : "（上次：" + lastError + "）");
        return "骑乘 " + kind + " 已走=" + String.format("%.1f", traveled) + "/" + want;
    }

    public void reset() {
        busy = false;
        start = null;
        lastError = null;
        if (lastVehicle != null) lastVehicle = null;
    }

    private Entity lastVehicle = null;

    public boolean start(ServerPlayer p, String kind, int distance) {
        if (busy || p == null) return false;
        this.kind = kind == null || kind.isBlank() ? "horse" : kind.trim().toLowerCase();
        this.want = Math.max(4, distance);
        this.start = p.blockPosition();
        this.traveled = 0;
        this.startedAt = System.currentTimeMillis();
        Entity mount = findMount(p, this.kind);
        if (mount == null) {
            lastError = "附近没有 " + this.kind;
            Log.info("[RIDE] 附近没有 " + this.kind);
            return false;
        }
        if (mount instanceof AbstractHorse h) {
            if (!h.isTamed()) {
                lastError = "马没驯服";
                return false;
            }
        }
        if (mount instanceof Pig pig && !pig.isSaddled()) {
            lastError = "猪没鞍";
            return false;
        }
        try {
            p.stopRiding();
            p.startRiding(mount, true);
        } catch (Throwable t) {
            lastError = "上不去：" + t;
            return false;
        }
        lastVehicle = mount;
        busy = true;
        Log.info("[RIDE] 上 " + this.kind + " @" + mount.blockPosition().toShortString()
                + " 目标=" + want + " 格");
        return true;
    }

    public void stop(ServerPlayer p) {
        if (p != null) {
            try { p.stopRiding(); } catch (Throwable ignored) {}
        }
        if (busy) Log.info("[RIDE] 中止：" + status());
        reset();
    }

    public void tick(ServerPlayer p) {
        if (!busy || p == null) return;
        long now = System.currentTimeMillis();
        try {
            Entity v = p.getVehicle();
            if (v == null) {
                finish(p, "下坐骑了");
                return;
            }
            // 服务端没有真实客户端输入：vanilla 的坐骑控制依赖骑手输入包（p.zza 不够），
            // 实测马/猪/船都原地不动。这里直接"驾驶"坐骑：沿朝向每 tick 前进一小步，
            // 前方两格必须是空气，否则停下（避免撞墙/穿地形）。
            double heading = headingYaw(p);
            double rad = Math.toRadians(heading);
            double step = 0.2;
            double nx = v.getX() - Math.sin(rad) * step;
            double nz = v.getZ() + Math.cos(rad) * step;
            BlockPos ahead = BlockPos.containing(nx, v.getY() + 0.1, nz);
            if (!passable(ServerActions.idAt((ServerLevel) v.level(), ahead))
                    || !passable(ServerActions.idAt((ServerLevel) v.level(), ahead.above()))) {
                finish(p, "前方被挡");
                return;
            }
            v.setPos(nx, v.getY(), nz);
            v.setYRot((float) heading);
            v.yRotO = v.getYRot();
            p.setYRot((float) heading);
            p.yRotO = p.getYRot();
            double d = Math.hypot(v.getX() - (start.getX() + 0.5),
                    v.getZ() - (start.getZ() + 0.5));
            traveled = Math.max(traveled, d);
            if (traveled >= want) {
                finish(p, "到达距离");
                return;
            }
            if (now - startedAt > 30_000) {
                finish(p, "超时");
            }
        } catch (Throwable t) {
            Log.warn("[RIDE] tick 异常：" + t);
            stop(p);
        }
    }

    private void finish(ServerPlayer p, String why) {
        try { p.stopRiding(); } catch (Throwable ignored) {}
        Log.info("[RIDE] 收工（" + why + "）：" + kind + " 走了 "
                + String.format("%.1f", traveled) + " 格");
        busy = false;
        lastVehicle = null;
        start = null;
        lastError = null;
    }

    private static boolean passable(String id) {
        return "air".equals(id) || id.endsWith("_water") || id.equals("water")
                || id.endsWith("_door") || id.endsWith("_fence_gate");
    }

    private double headingYaw(ServerPlayer p) {
        // 简单：朝起点外侧（+X）走；实际远距离会由寻路给方向
        if (start == null) return p.getYRot();
        double dx = p.getX() - (start.getX() + 0.5);
        double dz = p.getZ() - (start.getZ() + 0.5);
        if (Math.hypot(dx, dz) < 0.5) {
            return 0;   // 先朝 +X
        }
        return Math.toDegrees(Math.atan2(-dx, dz));
    }

    private Entity findMount(ServerPlayer p, String kind) {
        ServerLevel level = (ServerLevel) p.level();
        AABB box = p.getBoundingBox().inflate(8, 4, 8);
        Class<? extends Entity> cls = switch (kind) {
            case "boat" -> Boat.class;
            case "pig" -> Pig.class;
            default -> AbstractHorse.class;
        };
        Entity best = null;
        double bd = Double.MAX_VALUE;
        for (Entity e : level.getEntitiesOfClass(Entity.class, box)) {
            if (!cls.isInstance(e)) continue;
            double d = e.distanceToSqr(p);
            if (d < bd) {
                bd = d;
                best = e;
            }
        }
        return best;
    }
}
