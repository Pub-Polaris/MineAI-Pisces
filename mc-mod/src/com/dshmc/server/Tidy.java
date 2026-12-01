package com.dshmc.server;

import com.dshmc.brain.Memory;
import com.dshmc.bridge.Log;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

/**
 * 整理（M2）：把背包里"超保留量"的东西收进最近的箱子。
 *
 * 和 STORE 执行动作的区别：这是一个可独立启动/观察/自检的状态机，
 * 自己找箱子（8 格内，找不到查 Memory 40 格内）→ 走过去 → 反复 storeSurplus，
 * 直到没有可存的东西；用于"没有玩家在线时也把家收拾一下"。
 *
 * 由 FakePlayer.tick 每 10 tick 推一次，和 Farmer/Miner 一样不依赖脑开关。
 */
public final class Tidy {

    private Tidy() {}

    private static final Tidy INSTANCE = new Tidy();

    public static Tidy get() {
        return INSTANCE;
    }

    private boolean busy = false;
    private BlockPos chest = null;
    private int moved = 0;
    private int emptyRounds = 0;
    private long deadline = 0;
    private String lastError = null;

    public boolean isBusy() {
        return busy;
    }

    public int statsMoved() {
        return moved;
    }

    public String status() {
        if (!busy) return "空闲" + (lastError == null ? "" : "（上次：" + lastError + "）");
        return "整理中 已存=" + moved + (chest == null ? "" : " 箱子=" + chest.toShortString());
    }

    public void reset() {
        busy = false;
        chest = null;
        // moved 不清：收工后 statsMoved 要留给调用方/自检读（start 时再归零）
        emptyRounds = 0;
        deadline = 0;
        lastError = null;
    }

    public void stop(ServerPlayer p) {
        if (busy) Log.info("[TIDY] 中止：" + status());
        reset();
        if (p != null) ServerActions.stop(p);
    }

    public boolean start(ServerPlayer p) {
        if (busy || p == null) return false;
        BlockPos c = ServerInteract.nearestContainer(p, 8);
        if (c == null) c = Memory.get().nearestContainer(p, 40);
        if (c == null) {
            lastError = "no-container";
            Log.info("[TIDY] 附近没有容器");
            return false;
        }
        chest = c;
        moved = 0;
        emptyRounds = 0;
        busy = true;
        deadline = System.currentTimeMillis() + 60_000;
        Log.info("[TIDY] 开始整理 → " + c.toShortString());
        return true;
    }

    public void tick(ServerPlayer p) {
        if (!busy || p == null) return;
        try {
            long now = System.currentTimeMillis();
            if (now > deadline) {
                Log.info("[TIDY] 超时收工：已存 " + moved);
                lastError = "timeout";
                reset();
                return;
            }
            if (chest == null || !ServerInteract.canReach(p, chest)) {
                boolean went = ServerActions.walkTo(p, chest.getX(), chest.getY(),
                        chest.getZ(), 128, 20);
                if (!went) {
                    lastError = "no-path";
                    Log.info("[TIDY] 走不到箱子，放弃");
                    reset();
                }
                return;
            }
            int n = ServerInteract.storeSurplus(p, chest);
            if (n > 0) {
                moved += n;
                emptyRounds = 0;
                Memory.get().noteContainer(chest, "chest");
                return;
            }
            emptyRounds++;
            if (emptyRounds >= 3) {
                Log.info("[TIDY] 收工：已存 " + moved + " 件 @" + p.blockPosition().toShortString());
                reset();
            }
        } catch (Throwable t) {
            Log.warn("[TIDY] tick 异常：" + t);
            lastError = String.valueOf(t);
            reset();
        }
    }
}
