package com.dshmc.brain;

import com.dshmc.bridge.Log;
import com.dshmc.server.ServerActions;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

/**
 * 捡掉落物 —— 一个独立的状态机。
 *
 * 为什么单独一个类：
 *   · 它要跨越多个 tick（走近 → 站定 → 等原版拾取），塞在 BrainRunner 里会跟
 *     决策/失败退避/其他动作搅在一起；
 *   · 自检场景（`/dshmc selftest pickup`）要能**复用生产代码路径**，不能另写一套；
 *   · 拾取的坑全是"距离/时机"这种可观测事实（见下），单独一个类才好加日志。
 *
 * 🔴 两条实测教训：
 *   1. 原版拾取盒是 `Player.aiStep()` 里 `getBoundingBox().inflate(1.0, 0.5, 1.0)`
 *      扫 `ItemEntity` → `playerTouch`，有效中心距约 **1.42 格**。
 *      以前用 `d2 <= 4.0`（2 格）当"够近了"，于是她停在 2 格外空等 8 秒超时。
 *   2. A* 只到方块中心（`NODE_REACH=0.75`），最后 1~2 格必须用
 *      `ServerActions.approach()` 精走，否则永远差半格。
 */
public final class Pickup {

    private static final Pickup INSTANCE = new Pickup();

    public static Pickup get() {
        return INSTANCE;
    }

    /** 够得着的水平距离（留一点余量，别卡在 1.42 边界上） */
    private static final double REACH = 1.1;
    /** 垂直容差 */
    private static final double REACH_Y = 1.5;
    /** 捡不到就放弃（毫秒） */
    private static final long TIMEOUT_MS = 8000;

    private Entity target;
    private String name;
    private int before;
    private long until;
    private long nextReportAt;
    private boolean triedTouch;
    /** 第一次进入「够得着」范围的时刻（兜底要等一会儿再上，别抢原版） */
    private long reachAt = -1;

    private Pickup() {}

    public boolean isBusy() {
        return target != null;
    }

    /** 目标名字（诊断用） */
    public String targetName() {
        return name;
    }

    /** 这次拾取有没有用到兜底（调用原版 playerTouch）—— 用来验证原版拾取到底跑不跑 */
    public boolean usedFallback() {
        return triedTouch;
    }

    /** 开始捡这件掉落物。 */
    public boolean start(ServerPlayer p, Entity item) {
        if (!(item instanceof ItemEntity ie)) return false;
        ItemStack st = ie.getItem();
        if (st.isEmpty()) return false;
        name = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
        before = countItem(p, name);
        target = item;
        until = System.currentTimeMillis() + TIMEOUT_MS;
        nextReportAt = 0;
        triedTouch = false;
        reachAt = -1;
        // 🔴 先停下当前正在走的路：否则会一边"捡"一边沿着旧路走远
        //    （实测：拾取距离 1.7 → 20，8 秒后超时，物品还在原地）。
        ServerActions.stop(p);
        Log.info("[PICKUP] 目标 " + name + " " + pos(item) + " dist="
                + String.format("%.1f", Math.sqrt(item.distanceToSqr(p))) + " 背包=" + before);
        return true;
    }

    public void reset() {
        target = null;
        ServerActions.stopApproach();
    }

    /**
     * 每 tick 推进。
     *
     * @return -1 = 结束（不占用本 tick，交回正常决策）；1 = 正在捡（本 tick 算"在做"）
     */
    public int tick(ServerPlayer p) {
        Entity item = target;
        if (item == null) return -1;
        if (!(item instanceof ItemEntity ie)) {
            reset();
            return -1;
        }
        long now = System.currentTimeMillis();

        // 进背包/消失 = 成功
        if (item.isRemoved() || ie.getItem().isEmpty()) {
            int after = countItem(p, name);
            Log.info("[PICKUP] 拾起 " + name + "，背包 " + before + " → " + after);
            try {
                com.google.gson.JsonObject ev = new com.google.gson.JsonObject();
                ev.addProperty("item", name);
                ev.addProperty("before", before);
                ev.addProperty("after", after);
                ev.addProperty("fallback", triedTouch);
                com.dshmc.bridge.Trace.event("pickup", ev);
            } catch (Throwable ignored) {
            }
            reset();
            return -1;
        }
        if (now > until) {
            Log.info("[PICKUP] 超时放弃 dist=" + String.format("%.1f", Math.sqrt(item.distanceToSqr(p)))
                    + " me=" + pos(p) + " item=" + pos(item)
                    + " walking=" + ServerActions.isWalking()
                    + " approach=" + ServerActions.isApproaching());
            reset();
            return -1;
        }

        double dx = item.getX() - p.getX();
        double dy = item.getY() - p.getY();
        double dz = item.getZ() - p.getZ();
        double flat = Math.hypot(dx, dz);

        if (flat <= REACH && Math.abs(dy) <= REACH_Y) {
            if (reachAt < 0) reachAt = now;
            // 站到位了：原版每 tick 自己会拾取，这里只做观测与兜底
            if (now >= nextReportAt) {
                nextReportAt = now + 1000;
                Log.info("[PICKUP] 到位等拾取 dist=" + String.format("%.2f", flat)
                        + " dy=" + String.format("%.2f", dy)
                        + " hasDelay=" + ie.hasPickUpDelay()
                        + " age=" + ie.getAge()
                        + " freeSlot=" + p.getInventory().getFreeSlot());
                if (p.getInventory().getFreeSlot() < 0) {
                    Log.warn("[PICKUP] 背包满，捡不起来");
                } else if (!ie.hasPickUpDelay() && ie.getAge() > 20 && !triedTouch
                        && now - reachAt >= 1500) {
                    // 🔴 必须**等满 1.5 秒**再兜底：以前在"刚到位"的同一个 tick 就调用
                    //    playerTouch，等于抢在原版前面，于是误判成「假玩家吃不到 aiStep 拾取」。
                    triedTouch = true;
                    try {
                        ie.playerTouch(p);
                        Log.info("[PICKUP] 兜底：调用原版 playerTouch");
                    } catch (Throwable t) {
                        Log.warn("[PICKUP] playerTouch 失败：" + t);
                    }
                }
            }
            return 1;
        }
        reachAt = -1;

        // 还没到：先精走（1~2 格内），远的话交给 A*
        if (Math.abs(dy) <= REACH_Y) {
            if (!ServerActions.isApproaching() && !ServerActions.isWalking()) {
                ServerActions.approach(p, item.getX(), item.getY(), item.getZ());
            }
        } else if (dy < -1.5 && flat <= 4.0
                && !ServerActions.isApproaching() && !ServerActions.isWalking()) {
            // 🔴 掉落物掉到坎下：A* 每步只允许 ±1 格落差，4 格落差直接"找不到路"。
            //    直接朝它的水平位置走，让重力把人带下去（前方危险方块由 approach 自己判断）。
            Log.info("[PICKUP] 掉落物在下方 dy=" + String.format("%.1f", dy) + "，走近跳下");
            ServerActions.approach(p, item.getX(), item.getY(), item.getZ());
        } else if (!ServerActions.isWalking() && !ServerActions.isApproaching()) {
            BlockPos bp = item.blockPosition();
            ServerActions.walkTo(p, bp.getX(), bp.getY(), bp.getZ(), 32);
        }

        if (now >= nextReportAt) {
            nextReportAt = now + 1000;
            Log.info("[PICKUP] 状态 me=" + pos(p) + " item=" + pos(item)
                    + " dist=" + String.format("%.2f", flat)
                    + " dy=" + String.format("%.2f", dy)
                    + " walking=" + ServerActions.isWalking()
                    + " approach=" + ServerActions.isApproaching());
        }
        return 1;
    }

    /* --------------------------------------------------------------- 帮助 --- */

    private static String pos(Entity e) {
        return "@" + (int) Math.floor(e.getX()) + "," + (int) Math.floor(e.getY())
                + "," + (int) Math.floor(e.getZ());
    }

    /** 数背包里某个物品有几个（裸名）—— 自检也要用，所以是 public */
    public static int countItem(ServerPlayer p, String bareName) {
        var inv = p.getInventory();
        int n = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            if (BuiltInRegistries.ITEM.getKey(st.getItem()).getPath().equals(bareName)) n += st.getCount();
        }
        return n;
    }

    /** 最近的掉落物（给决策层与自检共用） */
    public static Entity nearestItem(ServerPlayer p, double radius) {
        var level = p.level();
        Entity best = null;
        double bestD = radius * radius;
        for (Entity e : level.getEntities(p, p.getBoundingBox().inflate(radius))) {
            if (!(e instanceof ItemEntity)) continue;
            double d = e.distanceToSqr(p);
            if (d < bestD) {
                bestD = d;
                best = e;
            }
        }
        return best;
    }

    /** 便于在日志里描述目标（自检/调试） */
    @Override
    public String toString() {
        return "Pickup{" + (name == null ? "none" : name) + "}";
    }

    /** 自检用：当前目标位置（无目标返回 null） */
    public Vec3 targetPos() {
        return target == null ? null : target.position();
    }
}
