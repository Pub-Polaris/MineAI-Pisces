package com.dshmc.server;

import com.dshmc.bridge.Log;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/**
 * 夜间临时庇护所（"把自己围起来"）。
 *
 * 背景：MCS 上 40 分钟里死了 49 次（夜里在出生点被怪围殴）。
 * 她会打、会跑，但没有床/房子时夜里没有"躲起来"的选择。
 * 这里是最小可用版：用 8 个方块把自己围成一圈（四面墙，各 2 格高），
 * 等天亮（或超时）再拆一面墙出来。不盖顶（骷髅仍可能射到，MVP 接受）。
 *
 * 由 FakePlayer.tick 每 10 tick 推，不依赖脑开关。
 */
public final class Shelter {

    private Shelter() {}

    private static final Shelter INSTANCE = new Shelter();

    public static Shelter get() {
        return INSTANCE;
    }

    private enum Phase { BUILD, WAIT, LEAVE, DONE }

    private static final int[][] DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    /** 8 面墙（4 方向 × 2 高） + 4 块边顶（墙顶上一层） + 1 块中心顶 */
    private static final int WALL_CELLS = 8;
    private static final int TOTAL_CELLS = 13;

    private boolean busy = false;
    private Phase phase = Phase.DONE;
    private BlockPos base = null;
    private int idx = 0;
    private int built = 0;
    private long deadline = 0;
    private long waitUntil = 0;
    private boolean testShort = false;
    private String lastError = null;

    public boolean isBusy() { return busy; }
    public int statsBuilt() { return built; }
    public boolean isDone() { return !busy; }

    public String status() {
        if (!busy) return "空闲" + (lastError == null ? "" : "（上次：" + lastError + "）");
        return "庇护所 " + phase + " 已放=" + built + "/" + TOTAL_CELLS
                + " @" + base.toShortString();
    }

    public void reset() {
        busy = false;
        phase = Phase.DONE;
        base = null;
        idx = 0;
        waitUntil = 0;
        deadline = 0;
        testShort = false;
    }

    public boolean start(ServerPlayer p) {
        return start(p, false);
    }

    public boolean start(ServerPlayer p, boolean shortWait) {
        if (busy || p == null) return false;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos b = p.blockPosition();
        // 脚下要实、身体/头顶要空、四面要有地方放墙
        if ("air".equals(ServerActions.idAt(level, b.below()))) {
            lastError = "脚下没地";
            return false;
        }
        for (int dy = 0; dy <= 1; dy++) {
            if (!level.getBlockState(b.above(dy)).isAir()) {
                lastError = "头顶不够";
                return false;
            }
        }
        String mat = ServerInteract.firstNonFlammable(p);
        if (mat == null) {
            lastError = "没有可用的方块";
            return false;
        }
        int have = ServerInteract.countItemBare(p, mat);
        if (have < WALL_CELLS) {
            lastError = "方块不够（至少 " + WALL_CELLS + " 个 " + mat + "）";
            return false;
        }
        if (have < TOTAL_CELLS) {
            Log.info("[SHELTER] 只有 " + have + " 块，只围墙不盖顶");
        }
        ServerActions.stop(p);
        // 🔴 必须站在方块中心：如果站在方块边缘（如 x=base+0.1），
        //    自己的 AABB 会与相邻格（墙）相交，useItemOn 放墙会失败（实测 built 6~8 抖动）。
        p.teleportTo(b.getX() + 0.5, b.getY(), b.getZ() + 0.5);
        p.setDeltaMovement(0, 0, 0);
        base = b;
        idx = 0;
        built = 0;
        phase = Phase.BUILD;
        busy = true;
        testShort = shortWait;
        deadline = System.currentTimeMillis() + 60_000;
        Log.info("[SHELTER] 开始围庇护所 @" + b.toShortString() + " 方块="
                + ServerInteract.firstNonFlammable(p));
        return true;
    }

    public void stop(ServerPlayer p) {
        if (busy) Log.info("[SHELTER] 中止：" + status());
        reset();
        if (p != null) ServerActions.stop(p);
    }

    public void tick(ServerPlayer p) {
        if (!busy || p == null || base == null) return;
        long now = System.currentTimeMillis();
        try {
            if (now > deadline && phase != Phase.WAIT) {
                lastError = "超时";
                finish(p);
                return;
            }
            ServerLevel level = (ServerLevel) p.level();
            switch (phase) {
                case BUILD -> {
                    String block = ServerInteract.firstNonFlammable(p);
                    if (block == null) {
                        lastError = "方块用完了";
                        finish(p);
                        return;
                    }
                    ServerInteract.holdBlock(p, block);
                    if (idx >= WALL_CELLS
                            && ServerInteract.countItemBare(p, block) <= 0) {
                        Log.info("[SHELTER] 材料用尽（" + built + " 块），只围墙，等天亮");
                        phase = Phase.WAIT;
                        waitUntil = now + (testShort ? 3000 : 240_000);
                        return;
                    }
                    if (idx >= TOTAL_CELLS) {
                        Log.info("[SHELTER] 墙+顶搭完了（" + built + "/" + TOTAL_CELLS + "），等天亮");
                        phase = Phase.WAIT;
                        waitUntil = now + (testShort ? 3000 : 240_000);
                        return;
                    }
                    BlockPos pos;
                    Direction face;
                    if (idx < WALL_CELLS) {
                        int dirI = idx / 2;
                        int dy = idx % 2;
                        int[] d = DIRS[dirI];
                        pos = base.offset(d[0], dy, d[1]);
                        face = Direction.UP;
                    } else if (idx < WALL_CELLS + 4) {
                        // 4 块边顶：放在墙顶正上方，靠墙顶支撑
                        int[] d = DIRS[idx - WALL_CELLS];
                        pos = base.offset(d[0], 2, d[1]);
                        face = Direction.UP;
                    } else {
                        // 中心顶：贴着西侧边顶横放（头顶上方）
                        pos = base.above(2);
                        face = Direction.EAST;
                    }
                    if (!level.getBlockState(pos).isAir()) {
                        // 已经有方块/被占：算完成一格
                        idx++;
                        return;
                    }
                    boolean ok = ServerActions.place(p, pos, Direction.UP);
                    if (!ok) Log.info("[SHELTER] 放置失败 " + pos.toShortString()
                            + " 手=" + p.getMainHandItem() + " pos=" + p.blockPosition());
                    if (ok) built++;
                    idx++;
                    Log.info("[SHELTER] 放墙 " + pos.toShortString() + " ok=" + ok
                            + " 进度=" + built);
                }
                case WAIT -> {
                    long tod = level.getDayTime() % 24000L;
                    boolean day = tod >= 0 && tod < 12000;
                    if (day || now >= waitUntil) {
                        Log.info("[SHELTER] 天亮了/等够了，拆墙出去");
                        phase = Phase.LEAVE;
                        idx = 0;
                    }
                }
                case LEAVE -> {
                    // 拆一面墙（2 格）走出去
                    int[] d = DIRS[0];
                    if (idx < 2) {
                        BlockPos wall = base.offset(d[0], idx, d[1]);
                        if (!level.getBlockState(wall).isAir()) {
                            ServerActions.dig(p, wall);
                        }
                        idx++;
                        return;
                    }
                    finish(p);
                }
                default -> finish(p);
            }
        } catch (Throwable t) {
            Log.warn("[SHELTER] tick 异常：" + t);
            lastError = String.valueOf(t);
            finish(p);
        }
    }

    private void finish(ServerPlayer p) {
        Log.info("[SHELTER] 收工：墙=" + built + (lastError == null ? "" : " 原因=" + lastError));
        reset();
        if (p != null) ServerActions.stop(p);
    }
}
