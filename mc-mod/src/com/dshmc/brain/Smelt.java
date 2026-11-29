package com.dshmc.brain;

import com.dshmc.bridge.Log;
import com.dshmc.server.ServerInteract;
import net.minecraft.server.level.ServerPlayer;

/**
 * 熔炼状态机：加料 → 等熔炉烧 → 取产物。
 *
 * 为什么需要独立状态机：`SMELT` 以前只做"加料"（furnacePut），烧好之后没人取，
 * 背包永远拿不到锭。也和 Pickup 一样，它要跨很多 tick，不能塞进一次 execute。
 *
 * 驱动：`FakePlayer.tick()` 每 10 tick 推一次（不依赖决策机开关），
 *      这样 `/dshmc furnace smelt` 在脑关掉时也能完成。
 */
public final class Smelt {

    private static final Smelt INSTANCE = new Smelt();

    /** 每件约 200 tick（10s），留余量 */
    private static final long PER_ITEM_MS = 12_000;

    private String target = null;
    private String source = null;
    private int need = 0;
    private int before = 0;
    private long startedAt = 0;
    private long deadline = 0;
    private long nextCheck = 0;
    private boolean busy = false;

    private Smelt() {}

    public static Smelt get() {
        return INSTANCE;
    }

    public boolean isBusy() {
        return busy;
    }

    public String targetName() {
        return target;
    }

    /* ------------------------------------------------------------ 启动 --- */

    /**
     * 开始熔炼 target x n。
     *
     * @return 是否成功开工（附近有熔炉、背包有原料、且有燃料）
     */
    public boolean start(ServerPlayer p, String targetItem, int n) {
        reset();
        if (p == null) return false;
        String t = targetItem == null || targetItem.isBlank() ? inferTarget(p) : targetItem;
        if (t == null) {
            Log.info("[SMELT] 不知道要烧什么（背包里没有可烧的）");
            return false;
        }
        // 🔴 同一个目标可能有多个来源（铁锭 = iron_ore 或 raw_iron）。
        //    以前只取 SMELT 里第一个 → 背包只有 raw_iron 时永远"没有原料"。
        java.util.List<String> sources = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, String> e : Plan.SMELT.entrySet()) {
            if (e.getValue().equals(t)) sources.add(e.getKey());
        }
        if (sources.isEmpty()) {
            Log.info("[SMELT] " + t + " 没有已知的熔炼来源");
            return false;
        }
        // 优先用背包里已有的来源
        sources.sort((a, b) -> Integer.compare(Pickup.countItem(p, b), Pickup.countItem(p, a)));
        String src = null;
        int put = 0;
        for (String candidate : sources) {
            int moved = ServerInteract.furnacePut(p, candidate, Math.max(1, n));
            if (moved > 0) {
                src = candidate;
                put = moved;
                break;
            }
        }
        if (src == null) {
            Log.info("[SMELT] 加不进料（附近没熔炉/没有原料/没有燃料）");
            return false;
        }
        target = t;
        source = src;
        need = Math.max(1, n);
        before = Pickup.countItem(p, t);
        startedAt = System.currentTimeMillis();
        deadline = startedAt + PER_ITEM_MS * need + 5_000;
        nextCheck = 0;
        busy = true;
        Log.info("[SMELT] 开始 " + src + " → " + t + " x" + need + "（背包已有 " + before + "）");
        return true;
    }

    /** 背包里第一个可烧的东西 → 它的产物 */
    private static String inferTarget(ServerPlayer p) {
        for (String src : Plan.SMELT.keySet()) {
            if (Pickup.countItem(p, src) > 0) return Plan.SMELT.get(src);
        }
        return null;
    }

    /* ------------------------------------------------------------ 推进 --- */

    /** 每 10 tick 调一次；完成/失败会自动 reset */
    public void tick(ServerPlayer p) {
        if (!busy || p == null) return;
        long now = System.currentTimeMillis();
        if (now < nextCheck) return;
        nextCheck = now + 500;
        try {
            // 先取产物
            ServerInteract.furnaceTake(p, target, need - got(p));
            int got = got(p);
            if (got >= need) {
                Log.info("[SMELT] 完成 " + target + " +" + got
                        + "（" + (now - startedAt) + "ms）");
                reset();
                return;
            }
            // 输入/燃料不够就补（furnacePut 会自动挑燃料）
            ServerInteract.furnacePut(p, source, need - got);
            if (now > deadline) {
                Log.info("[SMELT] 超时放弃 " + target + " got=" + got + "/" + need);
                reset();
            }
        } catch (Throwable t) {
            Log.warn("[SMELT] 状态机异常，停手：" + t);
            reset();
        }
    }

    private int got(ServerPlayer p) {
        return Pickup.countItem(p, target) - before;
    }

    public void reset() {
        target = null;
        source = null;
        need = 0;
        before = 0;
        busy = false;
        nextCheck = 0;
    }
}
