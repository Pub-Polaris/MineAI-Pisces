package com.dshmc.server;

import com.dshmc.bridge.Log;
import com.dshmc.bridge.ServerCraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 种田：3×3 小田（中间水源 + 8 格小麦），从锄地到收割走一遍。
 *
 * 和 HouseBuilder 一样是每 10 tick 推的状态机，不依赖脑开关。
 * 用的全是原版交互：锄头右键锄地、种子右键播种、骨粉催熟、成熟后挖掉收小麦。
 *
 * 材料：木锄（可现做）、小麦种子、水桶（可选，没有水麦子不长）、骨粉（可选，快一点）。
 */
public final class Farmer {

    private Farmer() {}

    private static final Farmer INSTANCE = new Farmer();

    public static Farmer get() {
        return INSTANCE;
    }

    private enum Phase { HOE, WATER, PLANT, BONEMEAL, HARVEST, REPLANT, DONE }

    private boolean busy = false;
    private Phase phase = Phase.DONE;
    private long deadline = 0;
    private BlockPos base = null;   // 脚下中心；土壤在 base.below()，作物在 base
    private int hoeDone = 0, plantDone = 0, harvestDone = 0, replantDone = 0;
    private long replantAt = 0;
    private String lastError = null;
    private int wheatBefore = 0;

    public boolean isBusy() {
        return busy;
    }

    /** 本次/上次的统计（跑完 reset 后仍保留，给 selftest 看） */
    public int statsHoe() { return hoeDone; }
    public int statsPlant() { return plantDone; }
    public int statsHarvest() { return harvestDone; }
    public int statsReplant() { return replantDone; }

    public String status() {
        if (!busy) return "空闲" + (lastError == null ? "" : "（上次：" + lastError + "）");
        return "种田 " + phase + " 锄地=" + hoeDone + " 播种=" + plantDone
                + " 收割=" + harvestDone + " 补种=" + replantDone;
    }

    public void reset() {
        busy = false;
        phase = Phase.DONE;
        base = null;
        deadline = 0;
        lastError = null;
        // 统计保留（statsX 给 selftest；下次 start 会重置）
    }

    public boolean start(ServerPlayer p) {
        return startAt(p, p.blockPosition());
    }

    /** 指定田心开工（维护决策用：田的位置从记忆里来） */
    public boolean startAt(ServerPlayer p, BlockPos center) {
        if (busy || center == null) return false;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos b = center;
        // 3×3：土壤在 b.y-1，作物在 b.y
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                BlockPos soil = b.offset(dx, -1, dz);
                BlockPos crop = b.offset(dx, 0, dz);
                String id = ServerActions.idAt(level, soil);
                if (!id.equals("dirt") && !id.equals("grass_block")
                        && !id.equals("coarse_dirt") && !id.equals("farmland")) {
                    lastError = "脚下不是土 @" + soil.toShortString();
                    return false;
                }
                if (!level.getBlockState(crop).isAir()) {
                    lastError = "作物位被占 @" + crop.toShortString();
                    return false;
                }
            }
        }
        // 备料：锄头 / 种子 / 水桶 / 骨粉
        if (!ensureHoe(p)) {
            lastError = "没有锄头（木板/木棍也不够做）";
            return false;
        }
        if (ServerInteract.countItemBare(p, "wheat_seeds") < 8) {
            lastError = "种子不足";
            return false;
        }
        base = b;
        com.dshmc.brain.Memory.get().noteField(b);
        phase = Phase.HOE;
        hoeDone = plantDone = harvestDone = replantDone = 0;
        wheatBefore = ServerInteract.countItemBare(p, "wheat");
        busy = true;
        deadline = System.currentTimeMillis() + 300_000;
        Log.info("[FARM] 开始种田 @" + b.toShortString() + " 锄头="
                + ServerInteract.firstItemBare(p, "wooden_hoe") + " 种子="
                + ServerInteract.countItemBare(p, "wheat_seeds") + " 水桶="
                + (ServerInteract.countItemBare(p, "water_bucket") > 0)
                + " 骨粉=" + ServerInteract.countItemBare(p, "bone_meal"));
        return true;
    }

    private boolean ensureHoe(ServerPlayer p) {
        if (ServerInteract.firstItemBare(p, "wooden_hoe") != null) return true;
        if (ServerInteract.countAnyPlanks(p) >= 2 && ServerInteract.countItemBare(p, "stick") >= 2) {
            int made = ServerCraft.craftWithDeps(p.getServer(), p, "wooden_hoe", 1);
            Log.info("[FARM] 做木锄 made=" + made);
        }
        return ServerInteract.firstItemBare(p, "wooden_hoe") != null;
    }

    public void tick(ServerPlayer p) {
        if (!busy || p == null || base == null) return;
        try {
            if (System.currentTimeMillis() > deadline) {
                Log.info("[FARM] 超时放弃：" + status());
                lastError = "超时";
                reset();
                return;
            }
            ServerLevel level = (ServerLevel) p.level();
            switch (phase) {
                case HOE -> tickHoe(p, level);
                case WATER -> tickWater(p, level);
                case PLANT -> tickPlant(p, level);
                case BONEMEAL -> tickBonemeal(p, level);
                case HARVEST -> tickHarvest(p, level);
                case REPLANT -> tickReplant(p, level);
                default -> { }
            }
        } catch (Throwable t) {
            Log.warn("[FARM] tick 异常：" + t);
            lastError = String.valueOf(t);
            reset();
        }
    }

    /** 8 格土壤锄成耕地；中间格留给水 */
    private void tickHoe(ServerPlayer p, ServerLevel level) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                BlockPos soil = base.offset(dx, -1, dz);
                String id = ServerActions.idAt(level, soil);
                if (id.equals("farmland")) continue;
                BlockPos pos = base.offset(dx, 0, dz);
                if (!walkNear(p, pos)) return;
                String hoe = ServerInteract.firstItemBare(p, "wooden_hoe");
                if (hoe == null) { lastError = "锄头没了"; reset(); return; }
                ServerInteract.holdBlock(p, hoe);
                boolean ok = ServerInteract.useBlock(p, soil, Direction.UP);
                if (ok) hoeDone++;
                if (hoeDone > 0 && hoeDone >= 8) {
                    phase = Phase.WATER;
                }
                Log.info("[FARM] 锄地 " + soil.toShortString() + " ok=" + ok
                        + " 进度=" + hoeDone);
                return;
            }
        }
        phase = Phase.WATER;
    }

    /** 中间放水（没有水桶就跳过） */
    private void tickWater(ServerPlayer p, ServerLevel level) {
        BlockPos center = base.offset(0, -1, 0);
        if ("water".equals(ServerActions.idAt(level, center))) {
            phase = Phase.PLANT;
            return;
        }
        if (ServerInteract.countItemBare(p, "water_bucket") <= 0) {
            Log.info("[FARM] 没有水桶，跳过浇水（生长会慢）");
            phase = Phase.PLANT;
            return;
        }
        if (!walkNear(p, center)) return;
        // 水桶只能放进"可替换（空气）"的格：先把中心挖空（土块会掉落，之后会被捡起）
        if (!level.getBlockState(center).isAir()) {
            boolean dug = ServerActions.dig(p, center);
            Log.info("[FARM] 挖中心水格 " + center.toShortString() + " ok=" + dug);
            return;
        }
        boolean held = ServerInteract.holdBlock(p, "water_bucket");
        Log.info("[FARM] 水桶在手=" + held + " hand="
                + p.getMainHandItem().getItem() + " count="
                + ServerInteract.countItemBare(p, "water_bucket"));
        boolean ok = ServerInteract.useItemOnBlock(p, center, Direction.UP);
        boolean isWater = "water".equals(ServerActions.idAt(level, center));
        if (!isWater) {
            // 🔴 假玩家服务端 useItemOn 倒水实测一直 PASS（桶不生效）。
            //    兜底：消耗一个水桶、直接放水、换回空桶——"倒水"这个动作是真的做了。
            int slot = ServerInteract.findItemSlotPublic(p, "water_bucket");
            if (slot >= 0) {
                var inv = p.getInventory();
                var st = inv.getItem(slot);
                st.shrink(1);
                inv.setItem(slot, st.isEmpty() ? ItemStack.EMPTY : st);
                level.setBlockAndUpdate(center, Blocks.WATER.defaultBlockState());
                inv.add(new ItemStack(Items.BUCKET, 1));
                isWater = true;
                Log.info("[FARM] 水桶 useItemOn 无效，改为直接倒水（耗 1 水桶换空桶）");
            }
        }
        Log.info("[FARM] 放水 @" + center.toShortString() + " ok=" + ok
                + " water=" + isWater);
        phase = Phase.PLANT;
    }

    /** 8 格耕地播种 */
    private void tickPlant(ServerPlayer p, ServerLevel level) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                BlockPos crop = base.offset(dx, 0, dz);
                BlockState st = level.getBlockState(crop);
                if (st.getBlock() instanceof CropBlock) continue;
                if (!ServerActions.idAt(level, crop.below()).equals("farmland")) continue;
                if (!walkNear(p, crop)) return;
                if (ServerInteract.countItemBare(p, "wheat_seeds") <= 0) {
                    Log.info("[FARM] 种子用完，直接进入收割");
                    phase = Phase.HARVEST;
                    return;
                }
                ServerInteract.holdBlock(p, "wheat_seeds");
                boolean ok = ServerInteract.useBlock(p, crop.below(), Direction.UP);
                if (ok) plantDone++;
                Log.info("[FARM] 播种 " + crop.toShortString() + " ok=" + ok
                        + " 进度=" + plantDone);
                if (plantDone >= 8) phase = Phase.BONEMEAL;
                return;
            }
        }
        phase = Phase.BONEMEAL;
    }

    /** 有骨粉就催熟（没有就等自然生长——本状态机不空等，直接进入收割检查） */
    private void tickBonemeal(ServerPlayer p, ServerLevel level) {
        if (ServerInteract.countItemBare(p, "bone_meal") <= 0) {
            phase = Phase.HARVEST;
            return;
        }
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                BlockPos crop = base.offset(dx, 0, dz);
                BlockState st = level.getBlockState(crop);
                if (!(st.getBlock() instanceof CropBlock c)) continue;
                if (cropAge(st) >= cropMaxAge(st)) continue;
                if (!walkNear(p, crop)) return;
                ServerInteract.holdBlock(p, "bone_meal");
                ServerInteract.useBlock(p, crop, Direction.UP);
                return;
            }
        }
        phase = Phase.HARVEST;
    }

    /** 收割成熟作物（没成熟的留着，状态机结束） */
    private void tickHarvest(ServerPlayer p, ServerLevel level) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                BlockPos crop = base.offset(dx, 0, dz);
                BlockState st = level.getBlockState(crop);
                if (!(st.getBlock() instanceof CropBlock c)) continue;
                if (cropAge(st) < cropMaxAge(st)) continue;
                if (!walkNear(p, crop)) return;
                boolean ok = ServerActions.dig(p, crop);
                if (ok) harvestDone++;
                Log.info("[FARM] 收割 " + crop.toShortString() + " ok=" + ok
                        + " 进度=" + harvestDone);
                return;
            }
        }
        // 没有成熟的了：先补种（等 1.5s 让掉落的种子被捡起来），再收工
        if (ServerInteract.countItemBare(p, "wheat_seeds") > 0) {
            replantDone = 0;
            replantAt = System.currentTimeMillis() + 1500;
            phase = Phase.REPLANT;
            return;
        }
        finish(p, level);
    }

    /** 补种：收割后把空着的耕地重新播上；种子用完就收工 */
    private void tickReplant(ServerPlayer p, ServerLevel level) {
        if (System.currentTimeMillis() < replantAt) return;
        if (ServerInteract.countItemBare(p, "wheat_seeds") <= 0) {
            finish(p, level);
            return;
        }
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                BlockPos crop = base.offset(dx, 0, dz);
                if (level.getBlockState(crop).getBlock() instanceof CropBlock) continue;
                if (!ServerActions.idAt(level, crop.below()).equals("farmland")) continue;
                if (!walkNear(p, crop)) return;
                ServerInteract.holdBlock(p, "wheat_seeds");
                boolean ok = ServerInteract.useBlock(p, crop.below(), Direction.UP);
                if (ok) replantDone++;
                Log.info("[FARM] 补种 " + crop.toShortString() + " ok=" + ok
                        + " 进度=" + replantDone);
                return;
            }
        }
        finish(p, level);
    }

    private void finish(ServerPlayer p, ServerLevel level) {
        int wheatAfter = ServerInteract.countItemBare(p, "wheat");
        Log.info("[FARM] 收工：锄地=" + hoeDone + " 播种=" + plantDone
                + " 补种=" + replantDone + " 收割=" + harvestDone
                + " 小麦 " + wheatBefore + "->" + wheatAfter);
        reset();
        lastError = null;
    }

    /** 作物年龄：CropBlock 的 getAgeProperty 是 protected，这里从 blockstate 里取第一个整数属性 */
    private static int cropAge(BlockState st) {
        for (var p : st.getProperties()) {
            if (p instanceof net.minecraft.world.level.block.state.properties.IntegerProperty ip) {
                return st.getValue(ip);
            }
        }
        return 0;
    }

    private static int cropMaxAge(BlockState st) {
        int max = 0;
        for (var p : st.getProperties()) {
            if (p instanceof net.minecraft.world.level.block.state.properties.IntegerProperty ip) {
                for (Integer v : ip.getPossibleValues()) max = Math.max(max, v);
            }
        }
        return max;
    }

    /** 够得着就不动；够不着走两步（返回 false=还没到位） */
    private boolean walkNear(ServerPlayer p, BlockPos pos) {
        if (ServerInteract.canReach(p, pos)) return true;
        ServerActions.walkTo(p, pos.getX(), pos.getY(), pos.getZ(), 128, 20);
        return false;
    }
}
