package com.dshmc.server;

import com.dshmc.brain.NightSafety;
import com.dshmc.bridge.Log;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;

/**
 * 夜间最小掩体（防幻翼）—— 用户口径："不盖完整房子"，只做最小保护。
 *
 * 背景（2026-12-02 审计 #2）：2 小时 8 次死亡，Phantom 3 次；死亡点都在开阔地。
 * 原版只有"有床就睡"，没床时她整夜露天站着/散步，正好给幻翼俯冲。
 *
 * 三级策略（全部复用现有动作原语，不新增状态机 tick）：
 *   1. 附近 12 格内有**现成有顶位置**（树冠/建筑/山体/屋檐）→ 走过去；
 *   2. 否则找一面实心坡，挖出 **1×2 壁龛**（脚/头两格挖掉，头顶那格天然当屋顶）；
 *   3. 平地没法挖 → 用 **4 格方块**（3 高墙 + 头顶顶盖）搭一个临时掩体。
 *
 * 为什么不做大型围合：用户明确不要自动盖房；而且 4 格就能挡幻翼俯冲，
 * 材料/时间成本低，白天可以不管它。
 *
 * 与 BrainRunner 的契约：每轮决策调一次 {@link #start(ServerPlayer)}，它只推进一步
 * （走一段 / 挖两格 / 放一格），没完成就返回 true 让下一轮继续；不会自己 tick。
 */
public final class NightShelter {

    private NightShelter() {}

    private static final NightShelter INSTANCE = new NightShelter();

    public static NightShelter get() {
        return INSTANCE;
    }

    /** 可当掩体材料的方块（白名单：别把食物/工具当地基） */
    private static final String[] COVER_BLOCKS = {
            "cobblestone", "dirt", "oak_planks", "oak_log", "stone", "gravel", "sand",
            "deepslate", "andesite", "diorite", "granite", "netherrack", "blackstone",
            "cobbled_deepslate", "mossy_cobblestone"
    };

    private int buildStage = 0;
    private int buildDir = -1;
    private BlockPos buildBase = null;
    private long buildAt = 0;
    private long lastLogAt = 0;
    private String lastError = null;

    public String lastError() {
        return lastError;
    }

    public void reset() {
        buildStage = 0;
        buildDir = -1;
        buildBase = null;
        buildAt = 0;
    }

    /* ------------------------------------------------ 世界判据（只读） --- */

    /**
     * 这一列头顶有没有"顶"。
     *
     * 两条判据取或（2026-12-03 实测修正）：
     *   1. **几何**：头顶正上方（feet+2）那格是实心方块 → 就是屋顶，挡得住幻翼俯冲；
     *   2. **天空光**：`Level.canSeeSky`（= LightLayer.SKY >= 15，见 BlockAndTintGetter）。
     *
     * 🔴 为什么必须加第 1 条：天空光是**排队异步重算**的，`setBlockAndUpdate` 放好顶盖的
     *    同一 tick 里 canSeeSky 仍返回 true。第一版 e2e `phantom-guard` 就是因此
     *    `covered=0`（9 块顶盖都已放下），并会让 NightShelter 搭完 4 格掩体后自己判失败。
     *    第 1 条不放宽生产语义 —— 实心方块本来就挡幻翼俯冲。
     */
    public static boolean covered(ServerLevel level, BlockPos feet) {
        if (level == null || feet == null) return false;
        if (level.getBlockState(feet.above(2)).isSolid()) return true;
        return !level.canSeeSky(feet);
    }

    /** 头顶见天（开阔地）。 */
    public static boolean exposed(ServerLevel level, BlockPos feet) {
        return !covered(level, feet);
    }

    /** 这一格能不能站：脚/头空气、脚下实心、脚下不是液体/火。 */
    public static boolean standable(ServerLevel level, BlockPos feet) {
        if (level == null || feet == null) return false;
        BlockState f = level.getBlockState(feet);
        BlockState h = level.getBlockState(feet.above());
        if (!f.isAir() || !h.isAir()) return false;
        if (!level.getBlockState(feet.below()).isSolid()) return false;
        String below = ServerActions.idAt(level, feet.below());
        return !"water".equals(below) && !"lava".equals(below) && !"fire".equals(below);
    }

    /**
     * 附近的有顶站立点，按距离近→远返回（最多 max 个）。
     * 挖壁龛前先找现成的：真实地形里树冠/山脚/屋檐很多，能不动手就不动手。
     */
    public static List<BlockPos> coveredSpots(ServerLevel level, BlockPos origin, int radius, int max) {
        List<BlockPos> out = new ArrayList<>();
        if (level == null || origin == null) return out;
        for (int r = 3; r <= Math.max(3, radius) && out.size() < max; r += 3) {
            for (int i = 0; i < 16 && out.size() < max; i++) {
                double ang = i * Math.PI * 2 / 16;
                int x = origin.getX() + (int) Math.round(Math.cos(ang) * r);
                int z = origin.getZ() + (int) Math.round(Math.sin(ang) * r);
                for (int dy = 2; dy >= -3; dy--) {
                    BlockPos feet = new BlockPos(x, origin.getY() + dy, z);
                    if (!standable(level, feet)) continue;
                    if (!covered(level, feet)) continue;
                    if (nearMonster(level, feet, 8)) continue;
                    out.add(feet);
                    break;
                }
            }
        }
        return out;
    }

    /** 死亡循环后用：找最近的（有顶 + 8 格无怪）落点；找不到返回 null。 */
    public static BlockPos findCoveredSpot(ServerLevel level, BlockPos origin, int radius) {
        List<BlockPos> list = coveredSpots(level, origin, radius, 1);
        return list.isEmpty() ? null : list.get(0);
    }

    private static boolean nearMonster(ServerLevel level, BlockPos pos, double r) {
        return !level.getEntitiesOfClass(net.minecraft.world.entity.monster.Monster.class,
                new AABB(pos).inflate(r)).isEmpty();
    }

    /**
     * 找一面能挖出 1×2 壁龛的实心坡。返回壁龛"脚部"坐标。
     *
     * 要求：脚/头/顶三格实心（挖掉脚+头后，头顶那格就是天然屋顶）、地板实心、
     * 不是液体/基岩。距离 1~3 格（伸手可挖）。对角也算，地形的坡面常常只在斜角。
     */
    public static BlockPos findDigSpot(ServerLevel level, BlockPos feet) {
        if (level == null || feet == null) return null;
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        for (int d = 1; d <= 3; d++) {
            for (int[] dir : dirs) {
                BlockPos t = feet.offset(dir[0] * d, 0, dir[1] * d);
                if (t.equals(feet)) continue;
                if (!diggable(level, t) || !diggable(level, t.above())) continue;
                if (!level.getBlockState(t.above(2)).isSolid()) continue; // 要有"天然屋顶"
                if (!level.getBlockState(t.below()).isSolid()) continue;  // 要有地板
                return t;
            }
        }
        return null;
    }

    /** 能挖的实心方块：排除液体/火/基岩/屏障（挖不动的别浪费时间）。 */
    private static boolean diggable(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (!st.isSolid()) return false;
        String id = ServerActions.idAt(level, pos);
        return !"bedrock".equals(id) && !"barrier".equals(id)
                && !"command_block".equals(id) && !"water".equals(id) && !"lava".equals(id);
    }

    /** 背包里够 4 格的掩体材料？ */
    public static boolean hasCoverBlocks(ServerPlayer p) {
        return firstCoverBlock(p) != null;
    }

    private static String firstCoverBlock(ServerPlayer p) {
        if (p == null) return null;
        for (String id : COVER_BLOCKS) {
            if (ServerInteract.countItemBare(p, id) >= NightSafety.COVER_BLOCKS) return id;
        }
        return null;
    }

    /** 4 格掩体的目标位置是否都空着（自检用；避免选到树里/墙里）。 */
    public static boolean buildSpaceFree(ServerLevel level, BlockPos feet, int dir) {
        int[][] off = NightSafety.coverOffsets(dir);
        for (int[] o : off) {
            if (!level.getBlockState(feet.offset(o[0], o[1], o[2])).isAir()) return false;
        }
        BlockPos wallBase = feet.offset(off[0][0], off[0][1], off[0][2]);
        return level.getBlockState(wallBase.below()).isSolid();
    }

    /* ---------------------------------------------------------- 行为 --- */

    /**
     * 推进一步：走到现成掩体 / 挖壁龛 / 放一格掩体方块。
     *
     * @return true = 这一步有进展（或已经在掩体里）；false = 本轮没办法（调用方记失败）
     */
    public boolean start(ServerPlayer p) {
        if (p == null) return false;
        try {
            ServerLevel level = (ServerLevel) p.level();
            BlockPos feet = p.blockPosition();
            if (covered(level, feet)) {
                reset();
                return true;
            }
            long now = System.currentTimeMillis();

            // 1) 附近现成有顶位置（最多试 3 个，走不过去就换下一个）
            for (BlockPos spot : coveredSpots(level, feet, 12, 3)) {
                if (ServerActions.walkTo(p, spot.getX(), spot.getY(), spot.getZ(), 96, 20)) {
                    if (now - lastLogAt > 5000) {
                        lastLogAt = now;
                        Log.info("[NIGHTSHELTER] 躲到有顶位置 " + spot.toShortString());
                    }
                    reset();
                    return true;
                }
            }

            // 2) 挖进土坡：挖掉脚/头两格，头顶那格留下当屋顶（零材料、最快）
            BlockPos dig = findDigSpot(level, feet);
            if (dig != null) {
                // 挖的时候必须站定：否则旧的回家路会把她带离这面墙
                ServerActions.stop(p);
                boolean ok = ServerActions.dig(p, dig) && ServerActions.dig(p, dig.above());
                if (ok) {
                    Log.info("[NIGHTSHELTER] 挖进土坡 " + dig.toShortString());
                    reset();
                    return true;
                }
                lastError = "dig-failed";
                return false;
            }

            // 3) 平地兜底：4 格临时掩体（3 高墙 + 头顶顶盖）
            return buildSome(p, level, feet, now);
        } catch (Throwable t) {
            lastError = String.valueOf(t);
            Log.warn("[NIGHTSHELTER] 异常：" + t);
            reset();
            return false;
        }
    }

    /** 平地搭 4 格掩体：每轮放一格，放完检查头顶是否真的被盖住。 */
    private boolean buildSome(ServerPlayer p, ServerLevel level, BlockPos feet, long now) {
        String block = firstCoverBlock(p);
        if (block == null) {
            lastError = "no-blocks";
            reset();
            return false;
        }
        if (ServerActions.isWalking()) ServerActions.stop(p);
        if (buildBase == null || !buildBase.equals(feet) || now - buildAt > 20_000) {
            buildBase = feet;
            buildAt = now;
            buildStage = 0;
            buildDir = chooseBuildDir(level, feet);
        }
        if (buildDir < 0) {
            lastError = "no-build-space";
            reset();
            return false;
        }
        int stage = Math.min(buildStage, NightSafety.COVER_BLOCKS - 1);
        int[] o = NightSafety.coverOffsets(buildDir)[stage];
        BlockPos target = feet.offset(o[0], o[1], o[2]);
        BlockState st = level.getBlockState(target);
        if (!st.isAir()) {
            if (st.isSolid()) {
                // 上一轮其实放成功了 / 地形本来就有这块：进入下一格
                buildStage++;
                buildAt = now;
                return buildStage >= NightSafety.COVER_BLOCKS ? finishBuild(level, feet) : true;
            }
            lastError = "blocked";
            reset();
            return false;
        }
        if (!ServerInteract.holdBlock(p, block)) {
            lastError = "hold-failed";
            reset();
            return false;
        }
        Direction face = stage < 3 ? Direction.UP : roofFace(buildDir);
        boolean placed = ServerActions.place(p, target, face);
        if (!placed && level.getBlockState(target).isAir()) {
            lastError = "place-failed";
            reset();
            return false;
        }
        buildStage++;
        buildAt = now;
        return buildStage >= NightSafety.COVER_BLOCKS ? finishBuild(level, feet) : true;
    }

    private boolean finishBuild(ServerLevel level, BlockPos feet) {
        boolean ok = covered(level, feet);
        if (ok) {
            Log.info("[NIGHTSHELTER] 4 格临时掩体完成 " + feet.toShortString());
        } else {
            lastError = "cover-incomplete";
        }
        reset();
        return ok;
    }

    /** 选一个四周都空、墙脚有地基的方向（0=东 1=南 2=西 3=北）。 */
    private static int chooseBuildDir(ServerLevel level, BlockPos feet) {
        for (int dir = 0; dir < 4; dir++) {
            if (buildSpaceFree(level, feet, dir)) return dir;
        }
        return -1;
    }

    /** 顶盖要贴在墙顶侧面：face 是从墙指向顶盖的方向。 */
    private static Direction roofFace(int dir) {
        return switch (Math.floorMod(dir, 4)) {
            case 0 -> Direction.WEST;   // 墙在东 → 从西面贴过去
            case 1 -> Direction.NORTH;  // 墙在南 → 从北面贴
            case 2 -> Direction.EAST;
            default -> Direction.SOUTH;
        };
    }

    /** 状态摘要（日志/自检用） */
    public String status() {
        return (lastError == null ? "空闲" : "上次：" + lastError)
                + (buildDir < 0 ? "" : " 搭掩体 " + buildStage + "/4 dir=" + buildDir);
    }
}
