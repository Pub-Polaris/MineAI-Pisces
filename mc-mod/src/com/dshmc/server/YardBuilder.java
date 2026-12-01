package com.dshmc.server;

import com.dshmc.bridge.Log;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;

/**
 * 建造扩展（M2）：在脚边围一圈 5×5 的围墙（院子），南面留一个 1 格宽、2 格高的门洞。
 *
 * 和 HouseBuilder 的区别：房子是"给人住的盒子"，院子是"围住一块地"；
 * 这里只做**围墙 + 门洞**，不盖顶、不放门，材料用不可燃方块（默认圆石）。
 *
 * 状态机由 FakePlayer.tick 每 10 tick 推一次；先从中心走到每列内侧，再放两层。
 */
public final class YardBuilder {

    private YardBuilder() {}

    private static final YardBuilder INSTANCE = new YardBuilder();

    public static YardBuilder get() {
        return INSTANCE;
    }

    /** 半径 2 = 5×5 外圈 */
    private static final int R = 2;
    private static final int WALL_H = 2;

    private boolean busy = false;
    private BlockPos center = null;
    private String block = "cobblestone";
    private final List<BlockPos> columns = new ArrayList<>();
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
        return "围院子 已放=" + placed + " 进度=" + idx + "/" + columns.size();
    }

    public void reset() {
        busy = false;
        center = null;
        columns.clear();
        idx = 0;
        // placed 不清：收工后 statsPlaced 要留给自检/调用方读（start 时归零）
        deadline = 0;
        lastError = null;
    }

    public void stop(ServerPlayer p) {
        if (busy) Log.info("[YARD] 中止：" + status());
        reset();
        if (p != null) ServerActions.stop(p);
    }

    /** 5×5 外圈（去掉南面门洞那一列） */
    private static List<BlockPos> ring(BlockPos c) {
        List<BlockPos> out = new ArrayList<>();
        for (int dx = -R; dx <= R; dx++) {
            for (int dz = -R; dz <= R; dz++) {
                boolean edge = Math.abs(dx) == R || Math.abs(dz) == R;
                if (!edge) continue;
                if (dx == 0 && dz == -R) continue;   // 门洞
                out.add(c.offset(dx, 0, dz));
            }
        }
        return out;
    }

    public boolean startAt(ServerPlayer p, BlockPos c) {
        if (busy || p == null || c == null) return false;
        List<BlockPos> cells = ring(c);
        int need = cells.size() * WALL_H;
        if (ServerInteract.countItemBare(p, block) < need) {
            lastError = "not-enough-" + block;
            Log.info("[YARD] 材料不够：需要 " + need + " 个 " + block);
            return false;
        }
        if (!ServerInteract.holdBlock(p, block)) {
            lastError = "no-material";
            return false;
        }
        center = c;
        columns.clear();
        columns.addAll(cells);
        idx = 0;
        placed = 0;
        busy = true;
        deadline = System.currentTimeMillis() + 180_000;
        Log.info("[YARD] 开始围院子 @" + c.toShortString() + " 列=" + columns.size()
                + " 需材料=" + need);
        return true;
    }

    public void tick(ServerPlayer p) {
        if (!busy || p == null) return;
        try {
            long now = System.currentTimeMillis();
            if (now > deadline) {
                lastError = "timeout";
                Log.info("[YARD] 超时收工：已放 " + placed);
                reset();
                return;
            }
            if (idx >= columns.size()) {
                // 院子围好 = 把家固定到这里（以后夜里回家/点灯都围绕它）
                try {
                    com.dshmc.brain.MotiveStore.get().setHome(
                            center.getX(), center.getY(), center.getZ());
                    Log.info("[YARD] 收工：已放 " + placed + " 块，home anchor 设为院子中心");
                } catch (Throwable t) {
                    Log.warn("[YARD] 设置 home 失败：" + t);
                }
                reset();
                return;
            }
            BlockPos col = columns.get(idx);
            // 站到"内侧一格"再放，避免自己站在要放的格子上
            int inX = Integer.compare(center.getX(), col.getX());
            int inZ = Integer.compare(center.getZ(), col.getZ());
            BlockPos stand = new BlockPos(col.getX() + inX, center.getY(), col.getZ() + inZ);
            if (!ServerInteract.canReach(p, col)) {
                boolean went = ServerActions.walkTo(p, stand.getX(), stand.getY(),
                        stand.getZ(), 128, 20);
                if (!went) {
                    // 单个格子走不到就跳过，别卡死整个院子
                    idx++;
                    lastError = "no-path";
                }
                return;
            }
            ServerInteract.holdBlock(p, block);
            ServerLevel level = (ServerLevel) p.level();
            for (int h = 0; h < WALL_H; h++) {
                BlockPos pos = col.above(h);
                if (!level.getBlockState(pos).isAir()) continue;
                if (ServerActions.place(p, pos, Direction.UP)) placed++;
            }
            idx++;
        } catch (Throwable t) {
            Log.warn("[YARD] tick 异常：" + t);
            lastError = String.valueOf(t);
            reset();
        }
    }
}
