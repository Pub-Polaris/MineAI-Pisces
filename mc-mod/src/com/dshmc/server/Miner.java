package com.dshmc.server;

import com.dshmc.bridge.Log;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.List;

/**
 * 下矿（M1 P3）：找矿 → 挖 → 插火把 → 回起点。
 *
 * 不是"挖一条阶梯矿道"（那需要会搭梯子），而是一个可验证的最小闭环：
 *   · 在 20 格、上下 12 格里找目标矿（含 deepslate 变种）；
 *   · 走到矿旁边（复用 A* 纯空气路径），换镐挖掉并等掉落物被捡起；
 *   · 有煤+木棍就做火把，地方太暗就插一支；
 *   · 挖够数量或附近没矿了，走回起点。
 *
 * 状态机由 FakePlayer.tick 每 10 tick 推一次，和 Farmer/HouseBuilder 一样不依赖脑开关。
 */
public final class Miner {

    private Miner() {}

    private static final Miner INSTANCE = new Miner();

    public static Miner get() {
        return INSTANCE;
    }

    private boolean busy = false;
    private BlockPos start = null;
    private BlockPos target = null;
    /** 挖完要去捡掉落物的位置 */
    private BlockPos collectAt = null;
    private String ore = "iron_ore";
    private int want = 3;
    private int mined = 0;
    private int torches = 0;
    private int torchPlaced = 0;
    private long deadline = 0;
    private long waitUntil = 0;
    private String lastError = null;

    public boolean isBusy() {
        return busy;
    }

    public int statsMined() { return mined; }
    public int statsTorches() { return torchPlaced; }

    public String status() {
        if (!busy) return "空闲" + (lastError == null ? "" : "（上次：" + lastError + "）");
        return "下矿 " + ore + " 已挖=" + mined + "/" + want + " 火把=" + torchPlaced
                + (target == null ? "" : " 目标=" + target.toShortString());
    }

    public void reset() {
        busy = false;
        collectAt = null;
        start = null;
        target = null;
        deadline = 0;
        waitUntil = 0;
        lastError = null;
    }

    public boolean start(ServerPlayer p, String oreId, int count) {
        if (busy || p == null) return false;
        ServerLevel level = (ServerLevel) p.level();
        this.ore = oreId == null || oreId.isBlank() ? "iron_ore" : oreId.trim();
        this.want = Math.max(1, count);
        this.start = p.blockPosition();
        this.mined = 0;
        this.torchPlaced = 0;
        this.target = findOre(level, p.blockPosition(), 20, 12);
        if (this.target == null) {
            lastError = "附近没有 " + this.ore;
            Log.info("[MINE] 附近没有 " + this.ore);
            return false;
        }
        // 有煤和木棍就做火把（没材料也不影响挖矿）
        ServerInteract.holdBlock(p, "stone_pickaxe");
        if (ServerInteract.countItemBare(p, "torch") == 0
                && ServerInteract.countItemBare(p, "coal") >= 1
                && ServerInteract.countItemBare(p, "stick") >= 2) {
            try {
                com.dshmc.bridge.ServerCraft.craftWithDeps(
                        level.getServer(), p, "torch", 4);
            } catch (Throwable ignored) {
            }
        }
        this.torches = ServerInteract.countItemBare(p, "torch");
        busy = true;
        deadline = System.currentTimeMillis() + 240_000;
        Log.info("[MINE] 开始下矿 " + this.ore + " x" + this.want
                + " @" + start.toShortString() + " 首个=" + target.toShortString()
                + " 火把=" + torches);
        return true;
    }

    public void stop(ServerPlayer p) {
        if (busy) Log.info("[MINE] 中止：" + status());
        reset();
        if (p != null) ServerActions.stop(p);
    }

    public void tick(ServerPlayer p) {
        if (!busy || p == null || start == null) return;
        long now = System.currentTimeMillis();
        try {
            if (now > deadline) {
                Log.info("[MINE] 超时，回起点：" + status());
                lastError = "超时";
                target = null;
                walkHome(p);
                return;
            }
            if (now < waitUntil) return;
            // 挖完先走到掉落物那里捡起来（掉落物有拾取半径，隔 3 格挖是捡不到的）
            if (collectAt != null) {
                double dx = p.getX() - (collectAt.getX() + 0.5);
                double dz = p.getZ() - (collectAt.getZ() + 0.5);
                if (Math.hypot(dx, dz) <= 1.6 || p.blockPosition().distSqr(collectAt) <= 4) {
                    collectAt = null;
                } else {
                    boolean went = ServerActions.walkTo(p, collectAt.getX(), collectAt.getY(),
                            collectAt.getZ(), 128, 20);
                    if (!went) collectAt = null;
                    return;
                }
            }
            ServerLevel level = (ServerLevel) p.level();

            // 1) 没有目标：挖够了就回家，否则再找
            if (target == null || isAir(level, target)) {
                if (mined >= want) {
                    if (walkHome(p)) reset();
                    return;
                }
                target = findOre(level, p.blockPosition(), 20, 12);
                if (target == null) {
                    Log.info("[MINE] 附近没矿了，回家（已挖 " + mined + "）");
                    if (walkHome(p)) reset();
                    return;
                }
            }

            // 2) 目标在脚下 ≥2 格：先挖阶梯矿道往下走（A* 走不过竖直落差）
            if (target.getY() < p.blockPosition().getY() - 1) {
                if (stairToward(p, target)) return;
            }

            // 2b) 走到矿旁边
            double dist = Math.sqrt(target.distToCenterSqr(p.getEyePosition()));
            // 3.6 格内直接挖：服务端 destroyBlock 的交互距离是 4.5（含眼高），
            // 之前用 2.8 会为了 0.8 格来回走，卡住时永远挖不到
            if (dist > 3.6) {
                BlockPos stand = standSpotNextTo(level, target);
                if (stand == null) {
                    target = null;
                    return;
                }
                boolean went = ServerActions.walkTo(p, stand.getX(), stand.getY(),
                        stand.getZ(), 128, 30);
                if (!went) {
                    lastError = "no-path";
                    target = null;
                }
                return;
            }

            // 3) 换镐、挖、等掉落被捡
            String pick = firstPickaxe(p);
            if (pick == null) {
                lastError = "no-pickaxe";
                reset();
                return;
            }
            ServerInteract.holdBlock(p, pick);
            boolean dug = ServerActions.dig(p, target);
            if (dug) {
                mined++;
                collectAt = target;
                waitUntil = now + 900;
                Log.info("[MINE] 挖到 " + ore + " @" + target.toShortString()
                        + " 进度=" + mined + "/" + want);
                placeTorchNear(level, p, target);
            } else {
                lastError = "dig-failed";
            }
            target = null;
        } catch (Throwable t) {
            Log.warn("[MINE] tick 异常：" + t);
            lastError = String.valueOf(t);
            reset();
        }
    }

    /** 朝目标方向下一阶台阶；返回 true = 这一 tick 已经在往下走 */
    private boolean stairToward(ServerPlayer p, BlockPos target) {
        double dx = target.getX() + 0.5 - p.getX();
        double dz = target.getZ() + 0.5 - p.getZ();
        double h = Math.hypot(dx, dz);
        if (h > 7) return false;              // 太远先走平路
        if (h < 1.2) {
            // 矿在正下方：直接往下挖一格（阶梯矿道最后一段）
            return ServerActions.digDownOne(p);
        }
        p.setYRot((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0));
        return ServerActions.digStairDown(p);
    }

    /** 走回起点；到了返回 true */
    private boolean walkHome(ServerPlayer p) {
        if (start == null) return true;
        double d = Math.hypot(p.getX() - start.getX(), p.getZ() - start.getZ());
        if (d <= 3) {
            Log.info("[MINE] 收工：已挖=" + mined + " 火把=" + torchPlaced
                    + " @" + p.blockPosition().toShortString());
            return true;
        }
        boolean ok = ServerActions.walkTo(p, start.getX(), start.getY(), start.getZ(), 192, 30);
        if (!ok) {
            lastError = "return-no-path";
            Log.info("[MINE] 回家走路失败，就地收工：" + p.blockPosition().toShortString());
            return true;
        }
        return false;
    }

    /** 地方太暗就在目标旁边插一支火把（有火把才做） */
    private void placeTorchNear(ServerLevel level, ServerPlayer p, BlockPos around) {
        try {
            if (torches <= 0) return;
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        BlockPos ground = around.offset(dx, dy, dz);
                        if (isAir(level, ground) || isAir(level, ground.above())) continue;
                        BlockPos placeAt = ground.above();
                        if (!isAir(level, placeAt) || !isAir(level, placeAt.above())) continue;
                        if (level.getMaxLocalRawBrightness(placeAt) >= 7) continue;
                        if (ServerInteract.countItemBare(p, "torch") <= 0) {
                            torches = 0;
                            return;
                        }
                        ServerInteract.holdBlock(p, "torch");
                        boolean ok = ServerInteract.useBlock(p, ground, Direction.UP);
                        if (ok) {
                            torchPlaced++;
                            torches--;
                            Log.info("[MINE] 插火把 @" + placeAt.toShortString());
                        }
                        return;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /* -------------------------------------------------------- 扫描/判定 --- */

    private static boolean isAir(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos).isAir();
    }

    private boolean matches(String id) {
        if (id == null) return false;
        return id.equals(ore) || id.equals("deepslate_" + ore)
                || id.endsWith("_" + ore);
    }

    /** 最近的目标矿；拿不到世界方块就返回 null */
    private BlockPos findOre(ServerLevel level, BlockPos center, int r, int ry) {
        BlockPos best = null;
        double bd = Double.MAX_VALUE;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dy = -ry; dy <= ry; dy++) {
                    BlockPos pos = center.offset(dx, dy, dz);
                    if (!matches(ServerActions.idAt(level, pos))) continue;
                    double d = pos.distToCenterSqr(center.getX() + 0.5, center.getY() + 0.5,
                            center.getZ() + 0.5);
                    if (d < bd) {
                        bd = d;
                        best = pos;
                    }
                }
            }
        }
        return best;
    }

    /** 方块旁边的可站立点（复用 A* 的判定思路） */
    private static BlockPos standSpotNextTo(ServerLevel level, BlockPos block) {
        List<int[]> dirs = new ArrayList<>();
        for (int[] d : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) dirs.add(d);
        for (int ring = 1; ring <= 2; ring++) {
            for (int[] d : dirs) {
                for (int dy = 0; dy >= -1; dy--) {
                    BlockPos stand = block.offset(d[0] * ring, dy, d[1] * ring);
                    if (standable(level, stand)) return stand;
                }
            }
        }
        return null;
    }

    private static boolean standable(ServerLevel level, BlockPos feet) {
        String id = ServerActions.idAt(level, feet);
        String up = ServerActions.idAt(level, feet.above());
        if (!passable(id) || !passable(up)) return false;
        return !"air".equals(ServerActions.idAt(level, feet.below()));
    }

    private static boolean passable(String id) {
        return "air".equals(id) || id.endsWith("_door") || id.endsWith("_fence_gate");
    }

    private static String firstPickaxe(ServerPlayer p) {
        for (String id : new String[]{"diamond_pickaxe", "iron_pickaxe", "stone_pickaxe",
                "wooden_pickaxe", "golden_pickaxe"}) {
            if (ServerInteract.countItemBare(p, id) > 0) return id;
        }
        return null;
    }

    /** 给调试/自检看：当前目标矿数（扫描） */
    public int scanOres(ServerPlayer p) {
        if (p == null) return 0;
        return findOres((ServerLevel) p.level(), p.blockPosition(), 20, 12).size();
    }

    private List<BlockPos> findOres(ServerLevel level, BlockPos center, int r, int ry) {
        List<BlockPos> out = new ArrayList<>();
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dy = -ry; dy <= ry; dy++) {
                    BlockPos pos = center.offset(dx, dy, dz);
                    if (matches(ServerActions.idAt(level, pos))) out.add(pos);
                }
            }
        }
        return out;
    }
}
