package com.dshmc.server;

import com.dshmc.bridge.Log;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.List;

/**
 * 夜间 "给家里点火把"：围绕 home anchor 的 4 个方向找可站位置，走过去插火把。
 *
 * 为什么：MCS 审计里夜里死亡/怪围家是主要来源；点灯能减少刷怪。
 * 复用 ServerActions 的放方块（火把 attach 在下方支撑块）。
 */
public final class HomeLight {

    private HomeLight() {}

    private static final HomeLight INSTANCE = new HomeLight();

    public static HomeLight get() {
        return INSTANCE;
    }

    private boolean busy = false;
    private BlockPos home = null;
    private final List<BlockPos> spots = new ArrayList<>();
    private int idx = 0;
    private int placed = 0;
    private long deadline = 0;
    private String lastError = null;

    public boolean isBusy() {
        return busy;
    }

    public int statsPlaced() {
        return placed;
    }

    public String status() {
        if (!busy) return "空闲" + (lastError == null ? "" : "（上次：" + lastError + "）");
        return "点灯 已放=" + placed + " 进度=" + idx + "/" + spots.size();
    }

    public void reset() {
        busy = false;
        home = null;
        spots.clear();
        idx = 0;
        deadline = 0;
        lastError = null;
    }

    public void stop(ServerPlayer p) {
        if (busy) Log.info("[LIGHT] 中止：" + status());
        reset();
        if (p != null) ServerActions.stop(p);
    }

    /** 距中心若干格、可站、地面可放火把的格子 */
    private static List<BlockPos> findSpots(ServerLevel level, BlockPos center, int[][] dirs) {
        List<BlockPos> out = new ArrayList<>();
        for (int[] d : dirs) {
            BlockPos base = center.offset(d[0], 0, d[1]);
            for (int dy = -2; dy <= 2; dy++) {
                BlockPos feet = base.above(dy);
                BlockPos ground = feet.below();
                if (!level.getBlockState(ground).isSolid()) continue;
                if (!level.getBlockState(feet).isAir()) continue;
                if (!level.getBlockState(feet.above()).isAir()) continue;
                String id = ServerActions.idAt(level, feet);
                if (!"air".equals(id)) continue;
                out.add(feet);
                break;
            }
        }
        return out;
    }

    /**
     * 在指定位置放一支火把（给玩家/黑暗处补光用）。
     * 要求：脚下有实心支撑、目标格与上方是空气、够得着。
     */
    public static boolean placeTorchAt(ServerPlayer p, BlockPos pos) {
        if (p == null || pos == null) return false;
        if (ServerInteract.countItemBare(p, "torch") < 1) return false;
        try {
            ServerLevel level = (ServerLevel) p.level();
            if (!level.getBlockState(pos.below()).isSolid()) return false;
            if (!"air".equals(ServerActions.idAt(level, pos))) return false;
            if (!"air".equals(ServerActions.idAt(level, pos.above()))) return false;
            if (!ServerInteract.canReach(p, pos)) {
                if (!ServerActions.walkTo(p, pos.getX(), pos.getY(), pos.getZ(), 96, 20)) {
                    return false;
                }
                if (!ServerInteract.canReach(p, pos)) return false;
            }
            ServerInteract.holdBlock(p, "torch");
            boolean ok = ServerActions.place(p, pos, Direction.UP)
                    || "torch".equals(ServerActions.idAt(level, pos));
            if (ok) Log.info("[TORCH] 补光 " + pos.toShortString());
            return ok;
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean start(ServerPlayer p) {
        if (p == null) return false;
        var anchor = com.dshmc.brain.MotiveStore.get().homeAnchor();
        BlockPos h = anchor == null ? p.blockPosition()
                : new BlockPos(anchor.x(), anchor.y(), anchor.z());
        return startAt(p, h, new int[][]{{2, 0}, {-2, 0}, {0, 2}, {0, -2}});
    }

    /**
     * 在玩家/指定区域附近点灯。
     * 1.21.1：敌对生物只在方块光照为 0 时生成；火把亮度 14、按曼哈顿距离每格减 1，
     * 所以单支火把在曼哈顿距离 ≤13 的范围内都保证方块光 ≥1（地面层 ≤12 格）。
     * 这里的偏移取 6/12 格（四条正方向），覆盖约 25×25 的地面安全区。
     */
    public boolean startAround(ServerPlayer p, BlockPos center) {
        if (p == null || center == null) return false;
        return startAt(p, center, new int[][]{
                {6, 0}, {-6, 0}, {0, 6}, {0, -6},
                {12, 0}, {-12, 0}, {0, 12}, {0, -12}});
    }

    private boolean startAt(ServerPlayer p, BlockPos h, int[][] dirs) {
        if (busy) return false;
        ServerLevel level = (ServerLevel) p.level();
        int count = ServerInteract.countItemBare(p, "torch");
        if (count < 1) {
            lastError = "no-torch";
            return false;
        }
        spots.clear();
        spots.addAll(findSpots(level, h, dirs));
        if (spots.isEmpty()) {
            lastError = "no-spot";
            return false;
        }
        home = h;
        idx = 0;
        placed = 0;
        deadline = System.currentTimeMillis() + 90_000;
        busy = true;
        ServerActions.stop(p);
        Log.info("[LIGHT] 开始点灯 中心=" + h.toShortString() + " 位置=" + spots.size()
                + " 火把=" + count);
        return true;
    }

    public void tick(ServerPlayer p) {
        if (!busy || p == null) return;
        try {
            long now = System.currentTimeMillis();
            if (now > deadline || idx >= spots.size() || ServerInteract.countItemBare(p, "torch") < 1) {
                Log.info("[LIGHT] 收工：已放 " + placed);
                reset();
                return;
            }
            BlockPos spot = spots.get(idx);
            if (!ServerInteract.canReach(p, spot)) {
                if (!ServerActions.walkTo(p, spot.getX(), spot.getY(), spot.getZ(), 96, 20)) {
                    idx++;
                }
                return;
            }
            ServerInteract.holdBlock(p, "torch");
            if (ServerActions.place(p, spot, Direction.UP)) {
                placed++;
            } else {
                lastError = "place-failed";
            }
            idx++;
        } catch (Throwable t) {
            Log.warn("[LIGHT] tick 异常：" + t);
            lastError = String.valueOf(t);
            reset();
        }
    }
}
