package com.dshmc.server;

import com.dshmc.bridge.Log;
import com.dshmc.bridge.ServerCraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import java.util.ArrayList;
import java.util.List;

/**
 * 盖屋（陪伴/生存的"家"）：搭一间 5×5、两层墙、平顶、留一扇门的小屋。
 *
 * 设计原则：
 *   · **只用原版方块交互**（换手 + 右键放置），不直接 setBlock —— 除了门的上半格；
 *   · 备料走已有链路：原木 → 木板（ServerCraft），门也从木板做；
 *   · 每次 tick 只做一小步（由 FakePlayer.tick 每 10 tick 推），和 Smelt 一样不依赖脑开关；
 *   · 竣工后把 home 锚点记到这里（她有个"家"了）。
 *
 * 为什么是"小屋"而不是通用蓝图：先把"从材料到结构到门到屋顶"这条链走通，
 * 蓝图再复杂都是数据问题。
 */
public final class HouseBuilder {

    private HouseBuilder() {}

    /** 墙高 2、屋顶 1 层，5×5：墙 16×2 - 门 2 = 30，屋顶 25，共 55 块木板 */
    private static final int SIZE = 5;
    private static final int WALL_H = 2;
    private static final int PLANKS_NEEDED = 30 + 25;

    private static final HouseBuilder INSTANCE = new HouseBuilder();

    public static HouseBuilder get() {
        return INSTANCE;
    }

    /** 一步：放哪个方块、在哪 */
    private record Step(BlockPos pos, String block, boolean doorUpper) {}

    private boolean busy = false;
    private long deadline = 0;
    private BlockPos corner = null;
    private final List<Step> steps = new ArrayList<>();
    private int index = 0;
    private int placed = 0;
    private int attempts = 0;
    private String lastError = null;

    public boolean isBusy() {
        return busy;
    }

    public String status() {
        if (!busy) return "空闲";
        return "盖屋 " + Math.min(index, steps.size()) + "/" + steps.size()
                + "（已放 " + placed + "）" + (lastError == null ? "" : " err=" + lastError);
    }

    public void reset() {
        busy = false;
        corner = null;
        steps.clear();
        index = 0;
        placed = 0;
        attempts = 0;
        deadline = 0;
        lastError = null;
    }

    /**
     * 开始盖屋：选址（她脚下 5×5 平地）→ 算材料 → 规划 → 备料。
     *
     * @return 是否成功开始（false 时用 status/lastError 看原因）
     */
    public boolean start(ServerPlayer p) {
        if (busy) return false;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos base = p.blockPosition();
        // 以她脚下为中心取 5×5；要求每列"脚下有支撑、身体两格空"
        BlockPos c = base.offset(-(SIZE / 2), 0, -(SIZE / 2));
        for (int dx = 0; dx < SIZE; dx++) {
            for (int dz = 0; dz < SIZE; dz++) {
                BlockPos feet = c.offset(dx, 0, dz);
                if (!level.getBlockState(feet.below()).isSolid()) {
                    lastError = "地面不平 @" + feet.toShortString();
                    return false;
                }
                if (!level.getBlockState(feet).isAir() || !level.getBlockState(feet.above()).isAir()) {
                    lastError = "脚下有东西 @" + feet.toShortString();
                    return false;
                }
            }
        }
        corner = c;
        steps.clear();
        // 墙（留门：南面中间两格）
        for (int y = 0; y < WALL_H; y++) {
            for (int dx = 0; dx < SIZE; dx++) {
                for (int dz = 0; dz < SIZE; dz++) {
                    boolean edge = dx == 0 || dz == 0 || dx == SIZE - 1 || dz == SIZE - 1;
                    if (!edge) continue;
                    if (dx == SIZE / 2 && dz == SIZE - 1) continue; // 门洞
                    steps.add(new Step(c.offset(dx, y, dz), "planks", false));
                }
            }
        }
        // 屋顶（整面 5×5）
        for (int dx = 0; dx < SIZE; dx++) {
            for (int dz = 0; dz < SIZE; dz++) {
                steps.add(new Step(c.offset(dx, WALL_H, dz), "planks", false));
            }
        }
        // 门：下半 + 上半
        steps.add(new Step(c.offset(SIZE / 2, 0, SIZE - 1), "door", false));
        steps.add(new Step(c.offset(SIZE / 2, 1, SIZE - 1), "door", true));

        // 备料
        boolean ok = ensureMaterials(p);
        if (!ok) {
            lastError = (lastError == null ? "" : lastError + "；") + "材料不够";
            reset();
            return false;
        }
        busy = true;
        deadline = System.currentTimeMillis() + 180_000;
        index = 0;
        placed = 0;
        attempts = 0;
        Log.info("[HOUSE] 开始盖屋 @" + corner.toShortString() + " 共 " + steps.size() + " 步");
        return true;
    }

    /** 备料：不够就从原木做木板、从木板做门 */
    private boolean ensureMaterials(ServerPlayer p) {
        if (ServerInteract.countAnyPlanks(p) < PLANKS_NEEDED) {
            int haveLogs = ServerInteract.countAnyLogs(p);
            if (haveLogs > 0) {
                int crafts = (PLANKS_NEEDED - ServerInteract.countAnyPlanks(p) + 3) / 4;
                int made = ServerCraft.craftWithDeps(p.getServer(), p, "oak_planks", crafts);
                Log.info("[HOUSE] 备料：原木 " + haveLogs + " 计划 " + crafts
                        + " 次木板，实际 made=" + made);
            }
        }
        if (ServerInteract.countAnyPlanks(p) < PLANKS_NEEDED) {
            lastError = "木板 " + ServerInteract.countAnyPlanks(p) + "/" + PLANKS_NEEDED;
            return false;
        }
        if (ServerInteract.countItemBare(p, "oak_door") <= 0) {
            int made = ServerCraft.craftWithDeps(p.getServer(), p, "oak_door", 1);
            Log.info("[HOUSE] 备料：门 made=" + made);
        }
        if (ServerInteract.countItemBare(p, "oak_door") <= 0) {
            lastError = "没有门";
            return false;
        }
        return true;
    }

    /** 每 10 tick 被 FakePlayer.tick 调用：走一步、放一块 */
    public void tick(ServerPlayer p) {
        if (!busy || p == null) return;
        try {
            if (System.currentTimeMillis() > deadline) {
                Log.info("[HOUSE] 超时，放弃：" + status());
                reset();
                return;
            }
            if (index >= steps.size()) {
                finish(p);
                return;
            }
            Step s = steps.get(index);
            if (corner == null) { reset(); return; }
            ServerLevel level = (ServerLevel) p.level();
            // 门上半格：原版放门会自动成两格；上半这里直接补，避免第二个门物品
            if (s.doorUpper()) {
                level.setBlockAndUpdate(s.pos(), Blocks.OAK_DOOR.defaultBlockState()
                        .setValue(DoorBlock.FACING, Direction.NORTH)
                        .setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));
                index++;
                placed++;
                return;
            }
            String id = level.getBlockState(s.pos()).getBlock() instanceof net.minecraft.world.level.block.AirBlock
                    ? "air" : com.dshmc.server.ServerActions.idAt(level, s.pos());
            if (!"air".equals(id)) {
                index++;   // 已经有了（门洞/已放置）
                return;
            }
            if (!ServerInteract.canReach(p, s.pos())) {
                BlockPos target = s.pos();
                ServerActions.walkTo(p, target.getX(), target.getY(), target.getZ(), 128, 20);
                attempts++;
                if (attempts > 8) {
                    lastError = "走不到 " + s.pos().toShortString();
                    reset();
                }
                return;
            }
            attempts = 0;
            Direction face = attachFace(level, s.pos());
            if (face == null) {
                lastError = "找不到依附面 " + s.pos().toShortString();
                reset();
                return;
            }
            boolean ok;
            if (s.block().equals("door")) {
                String door = ServerInteract.firstItemBare(p, "oak_door");
                ok = door != null && ServerInteract.holdBlock(p, door)
                        && ServerActions.place(p, s.pos(), face);
            } else {
                String plank = ServerInteract.firstAnyPlanks(p);
                ok = plank != null && ServerInteract.holdBlock(p, plank)
                        && ServerActions.place(p, s.pos(), face);
            }
            if (ok) {
                placed++;
                index++;
            } else {
                lastError = "放不进去 " + s.pos().toShortString();
                reset();
            }
        } catch (Throwable t) {
            Log.warn("[HOUSE] tick 异常：" + t);
            reset();
        }
    }

    private void finish(ServerPlayer p) {
        busy = false;
        BlockPos center = corner.offset(SIZE / 2, 0, SIZE / 2);
        com.dshmc.brain.MotiveStore.get().setHome(center.getX(), center.getY(), center.getZ());
        com.dshmc.brain.Memory.get().noteContainer(center, "house");
        Log.info("[HOUSE] 竣工 @" + corner.toShortString() + " 共放 " + placed
                + " 块，家锚点已设到 " + center.toShortString());
        corner = null;
        steps.clear();
        index = 0;
    }

    /** 找一个"已存在的相邻方块"来决定放置面 */
    private static Direction attachFace(ServerLevel level, BlockPos pos) {
        if (level.getBlockState(pos.below()).isSolid()) return Direction.UP;
        for (Direction d : new Direction[]{Direction.NORTH, Direction.SOUTH,
                Direction.EAST, Direction.WEST, Direction.DOWN}) {
            if (level.getBlockState(pos.relative(d.getOpposite())).isSolid()) return d;
        }
        return null;
    }
}
