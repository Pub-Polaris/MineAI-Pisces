package com.dshmc.server;

import com.dshmc.brain.Pickup;
import com.dshmc.bridge.Log;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.BrewingStandBlock;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.EnchantingTableBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayList;
import java.util.List;

/**
 * 交互工具：聊天、跟随、放置、容器/熔炉、状态自述。
 *
 * 为什么单独一个类：这些是"她与世界/玩家交互"的原语，既给 `/dshmc` 指令用，
 * 也给决策机的动作层用（FOLLOW_PLAYER / PLACE / SMELT）。放在 ServerActions 会让那个文件
 * 继续膨胀，而且它们大多**不是逐 tick 的动作**、更像一次性交互。
 */
public final class ServerInteract {

    /** 交互距离（原版 4.5；找容器可以 8 格，但操作必须在交互距离内） */
    private static final double REACH = 4.5;

    /** 常见燃料（优先煤/炭，其次木制品） */
    private static final String[] FUELS = {"coal", "charcoal", "oak_log", "birch_log",
            "spruce_log", "oak_planks", "birch_planks", "stick"};

    private ServerInteract() {}

    /* ------------------------------------------------------------ 聊天 --- */

    /** 以她的名义说一句话（服务端广播成聊天，足够人类可读） */
    public static boolean say(ServerPlayer p, String text) {
        if (p == null || text == null || text.isBlank()) return false;
        try {
            String name = p.getGameProfile().getName();
            p.getServer().getPlayerList()
                    .broadcastSystemMessage(Component.literal("<" + name + "> " + text), false);
            Log.info("[SAY] " + text);
            return true;
        } catch (Throwable t) {
            Log.warn("[SAY] 失败：" + t);
            return false;
        }
    }

    /* ------------------------------------------------------------ 跟随 --- */

    /** 走向最近的真人玩家（排除自己）。没有玩家就返回 false。 */
    public static boolean followNearestPlayer(ServerPlayer p, String preferredName) {
        if (p == null) return false;
        ServerPlayer target = null;
        double best = 1e9;
        for (ServerPlayer other : p.getServer().getPlayerList().getPlayers()) {
            if (other == p || other.isRemoved()) continue;
            if (preferredName != null && !preferredName.isBlank()
                    && !preferredName.equalsIgnoreCase(other.getGameProfile().getName())) {
                continue;
            }
            double d = other.distanceToSqr(p);
            if (d < best) {
                best = d;
                target = other;
            }
        }
        if (target == null) return false;
        if (best < 4) return true;   // 已经够近
        return ServerActions.walkTo(p, target.getBlockX(), target.getBlockY(),
                target.getBlockZ(), 256, 30);
    }

    /* ------------------------------------------------------------ 放置 --- */

    /**
     * 把背包里指定方块放到她面前。
     *
     * @return 真的放上去了才 true（看方块变化，不看 gameMode 返回）
     */
    public static boolean placeFromInventory(ServerPlayer p, String bareBlock) {
        if (p == null || bareBlock == null) return false;
        ServerLevel level = (ServerLevel) p.level();
        int slot = findItemSlot(p, bareBlock);
        if (slot < 0) {
            Log.info("[PLACE] 背包里没有 " + bareBlock);
            return false;
        }
        // 🔴 必须先把方块换到主手：place() 用的是 getMainHandItem()。
        //    以前直接调 place()，手上是空的 → useItemOn 返回 true 但什么都没放（air -> air）。
        if (!holdItem(p, slot)) {
            Log.info("[PLACE] 换不到手上：" + bareBlock);
            return false;
        }
        Direction facing = p.getDirection();
        BlockPos feet = p.blockPosition();
        String hand = idOf(p.getMainHandItem());
        int tried = 0;
        // 在她周围 5×3×5 里找"空气 + 有依附面"的位置；先试面前的，再试其他
        List<BlockPos> candidates = new ArrayList<>();
        for (int dy = 0; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    BlockPos t = feet.offset(dx, dy, dz);
                    if (t.equals(feet)) continue;
                    if (!level.getBlockState(t).isAir()) continue;
                    candidates.add(t);
                }
            }
        }
        // 面前的优先（dx,dz 与视线一致、距离近的优先）
        candidates.sort((a, b) -> Double.compare(
                a.distToCenterSqr(p.position()) + aheadPenalty(a, feet, facing),
                b.distToCenterSqr(p.position()) + aheadPenalty(b, feet, facing)));
        for (BlockPos t : candidates) {
            if (tried >= 12) break;
            for (Direction face : Direction.values()) {
                BlockPos against = t.relative(face.getOpposite());
                if (level.getBlockState(against).isAir()) continue;
                if (tried++ >= 12) break;
                String before = ServerActions.idAt(level, t);
                boolean ok = ServerActions.place(p, t, face);
                String after = ServerActions.idAt(level, t);
                if (!before.equals(after)) {
                    Log.info("[PLACE] " + bareBlock + " hand=" + hand + " @ " + t.toShortString()
                            + " face=" + face + " ok=" + ok + " " + before + " -> " + after);
                    return true;
                }
            }
        }
        Log.info("[PLACE] 周围没有能放的位置（" + bareBlock + "，试了 " + tried + " 次）");
        return false;
    }

    /** 面前的位置优先（惩罚在背后/远处的候选） */
    private static double aheadPenalty(BlockPos t, BlockPos feet, Direction facing) {
        BlockPos delta = t.subtract(feet);
        int dot = delta.getX() * facing.getStepX() + delta.getZ() * facing.getStepZ();
        return dot >= 0 ? 0 : 2.0;
    }

    /* ---------------------------------------------------------- 容器 --- */

    /** 最近的容器方块（箱子/熔炉/木桶…） */
    public static BlockPos nearestContainer(ServerPlayer p, int radius) {
        ServerLevel level = (ServerLevel) p.level();
        BlockPos base = p.blockPosition();
        BlockPos best = null;
        double bd = 1e9;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos q = base.offset(dx, dy, dz);
                    BlockEntity be = level.getBlockEntity(q);
                    if (!(be instanceof Container)) continue;
                    double d = q.distToCenterSqr(p.position());
                    if (d < bd) {
                        bd = d;
                        best = q;
                    }
                }
            }
        }
        return best;
    }

    /** 从容器里取 item 到背包 */
    public static boolean canReach(ServerPlayer p, BlockPos pos) {
        return p != null && pos != null
                && pos.distToCenterSqr(p.position()) <= REACH * REACH;
    }

    public static int withdraw(ServerPlayer p, BlockPos pos, String item, int want) {
        if (!canReach(p, pos)) {
            Log.info("[CHEST] 太远，够不着 " + pos);
            return 0;
        }
        Container c = containerAt(p, pos);
        if (c == null) return 0;
        int moved = 0;
        for (int i = 0; i < c.getContainerSize() && moved < want; i++) {
            ItemStack st = c.getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
            if (!id.equals(item)) continue;
            int take = Math.min(want - moved, st.getCount());
            ItemStack copy = st.copyWithCount(take);
            if (!p.getInventory().add(copy)) break;
            st.shrink(take);
            c.setItem(i, st.isEmpty() ? ItemStack.EMPTY : st);
            moved += take;
        }
        Log.info("[CHEST] 取出 " + item + " x" + moved + " @ " + pos.toShortString());
        return moved;
    }

    /** 把背包里的 item 放进容器 */
    public static int deposit(ServerPlayer p, BlockPos pos, String item, int want) {
        if (!canReach(p, pos)) {
            Log.info("[CHEST] 太远，够不着 " + pos);
            return 0;
        }
        Container c = containerAt(p, pos);
        if (c == null) return 0;
        int moved = 0;
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize() && moved < want; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
            if (!id.equals(item)) continue;
            int put = Math.min(want - moved, st.getCount());
            ItemStack copy = st.copyWithCount(put);
            int left = put;
            for (int s = 0; s < c.getContainerSize() && left > 0; s++) {
                ItemStack slot = c.getItem(s);
                if (slot.isEmpty()) {
                    c.setItem(s, copy.copyWithCount(left));
                    left = 0;
                } else if (ItemStack.isSameItemSameComponents(slot, copy)) {
                    int room = Math.min(left, slot.getMaxStackSize() - slot.getCount());
                    if (room > 0) {
                        slot.grow(room);
                        left -= room;
                        c.setItem(s, slot);
                    }
                }
            }
            int done = put - left;
            st.shrink(done);
            if (st.isEmpty()) inv.setItem(i, ItemStack.EMPTY);
            moved += done;
        }
        Log.info("[CHEST] 存入 " + item + " x" + moved + " @ " + pos.toShortString());
        return moved;
    }

    /**
     * 把她"多余的东西"存进容器（保留常用量，别把工具/食物交出去）。
     *
     * 规则（MVP）：工具/食物/盔甲全留；原木留 8、圆石 16、木板/木棍/煤各 8、
     * 工作台留 2、熔炉留 1；其余同类物品超过保留量的部分存箱。
     *
     * @return 实际存进去的总件数
     */
    public static int storeSurplus(ServerPlayer p, BlockPos pos) {
        if (!canReach(p, pos)) return 0;
        Container c = containerAt(p, pos);
        if (c == null) return 0;
        java.util.Map<String, Integer> keep = new java.util.HashMap<>();
        keep.put("oak_log", 8);
        keep.put("cobblestone", 16);
        keep.put("oak_planks", 8);
        keep.put("stick", 8);
        keep.put("coal", 8);
        keep.put("charcoal", 8);
        keep.put("crafting_table", 2);
        keep.put("furnace", 1);
        java.util.Map<String, Integer> counts = new java.util.HashMap<>();
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            counts.merge(idOf(st), st.getCount(), Integer::sum);
        }
        int moved = 0;
        for (var e : new java.util.ArrayList<>(counts.entrySet())) {
            String id = e.getKey();
            int total = e.getValue();
            if (isKeepAlways(id)) continue;
            int keepN = keep.getOrDefault(id, 0);
            int surplus = total - keepN;
            if (surplus <= 0) continue;
            moved += deposit(p, pos, id, surplus);
        }
        if (moved > 0) Log.info("[STORE] 存进 " + pos.toShortString() + " 共 " + moved + " 件");
        return moved;
    }

    /** 这些东西永远不存：食物、工具、武器、盔甲、工作台以外的非堆叠物 */
    private static boolean isKeepAlways(String id) {
        if (id.endsWith("_pickaxe") || id.endsWith("_axe") || id.endsWith("_sword")
                || id.endsWith("_shovel") || id.endsWith("_hoe") || id.endsWith("_helmet")
                || id.endsWith("_chestplate") || id.endsWith("_leggings")
                || id.endsWith("_boots") || id.equals("shield") || id.equals("bow")
                || id.equals("arrow") || id.equals("torch") || id.equals("bucket")) {
            return true;
        }
        return id.equals("bread") || id.equals("apple") || id.equals("carrot")
                || id.equals("potato") || id.equals("beef") || id.equals("chicken")
                || id.equals("porkchop") || id.equals("mutton") || id.equals("cod")
                || id.equals("salmon") || id.equals("cooked_beef") || id.equals("cooked_chicken")
                || id.equals("cooked_porkchop") || id.equals("cooked_mutton")
                || id.equals("rotten_flesh");
    }

    /* ------------------------------------------------------ 搭桥用 --- */

    /** 不可燃方块白名单（搭岩浆桥只能用这些；木头/木板/羊毛会烧掉） */
    private static final String[] BRIDGE_BLOCKS = {"cobblestone", "stone", "dirt", "gravel",
            "andesite", "diorite", "granite", "deepslate", "tuff", "calcite", "mud",
            "packed_mud", "blackstone", "basalt", "clay"};

    /** 背包里不可燃方块总数 */
    public static int nonFlammableCount(ServerPlayer p) {
        if (p == null) return 0;
        int n = 0;
        for (String id : BRIDGE_BLOCKS) n += Pickup.countItem(p, id);
        return n;
    }

    /** 背包里第一种不可燃方块（没有返回 null） */
    public static String firstNonFlammable(ServerPlayer p) {
        if (p == null) return null;
        for (String id : BRIDGE_BLOCKS) {
            if (Pickup.countItem(p, id) > 0) return id;
        }
        return null;
    }

    /** 把指定方块换到主手（搭桥/放置用） */
    public static boolean holdBlock(ServerPlayer p, String bareId) {
        int slot = findItemSlot(p, bareId);
        return slot >= 0 && holdItem(p, slot);
    }

    /* ------------------------------------------------------ 装备/盔甲 --- */

    /** 材质等级（越高越好）；不是盔甲返回 0 */
    private static int armorRank(String id) {
        if (id == null || id.isEmpty()) return 0;
        if (!(id.endsWith("_helmet") || id.endsWith("_chestplate")
                || id.endsWith("_leggings") || id.endsWith("_boots"))) {
            return 0;
        }
        if (id.startsWith("netherite_")) return 6;
        if (id.startsWith("diamond_")) return 5;
        if (id.startsWith("iron_")) return 4;
        if (id.startsWith("chainmail_")) return 3;
        if (id.startsWith("golden_")) return 2;
        if (id.startsWith("leather_")) return 1;
        if (id.equals("turtle_helmet")) return 4;
        return 1;
    }

    /**
     * 自动穿最好的盔甲：按槽位（头/胸/腿/脚）比较材质，换下来的放回背包。
     * 只在假玩家身上用（死亡后装备会掉，复活后要能重新穿）。
     *
     * @return 实际换上的件数
     */
    public static int equipArmor(ServerPlayer p) {
        if (p == null) return 0;
        int worn = 0;
        var inv = p.getInventory();
        net.minecraft.world.entity.EquipmentSlot[] slots = {
                net.minecraft.world.entity.EquipmentSlot.HEAD,
                net.minecraft.world.entity.EquipmentSlot.CHEST,
                net.minecraft.world.entity.EquipmentSlot.LEGS,
                net.minecraft.world.entity.EquipmentSlot.FEET};
        for (var slot : slots) {
            String cur = "";
            ItemStack curStack = p.getItemBySlot(slot);
            if (!curStack.isEmpty()) {
                cur = net.minecraft.core.registries.BuiltInRegistries.ITEM
                        .getKey(curStack.getItem()).getPath();
            }
            int bestRank = armorRank(cur);
            int bestSlot = -1;
            int mainSlots = Math.min(36, inv.getContainerSize());
            for (int i = 0; i < mainSlots; i++) {
                ItemStack st = inv.getItem(i);
                if (st.isEmpty()) continue;
                String id = net.minecraft.core.registries.BuiltInRegistries.ITEM
                        .getKey(st.getItem()).getPath();
                int r = armorRank(id);
                if (r > bestRank) {
                    bestRank = r;
                    bestSlot = i;
                }
            }
            if (bestSlot < 0) continue;
            ItemStack st = inv.getItem(bestSlot);
            inv.setItem(bestSlot, ItemStack.EMPTY);
            p.setItemSlot(slot, st);
            if (!curStack.isEmpty()) {
                if (!inv.add(curStack.copy())) {
                    p.drop(curStack.copy(), false);
                }
            }
            worn++;
        }
        if (worn > 0) {
            Log.info("[ARMOR] 换上 " + worn + " 件：" + summarizeArmor(p));
        }
        return worn;
    }

    private static String summarizeArmor(ServerPlayer p) {
        StringBuilder sb = new StringBuilder();
        for (var slot : new net.minecraft.world.entity.EquipmentSlot[]{
                net.minecraft.world.entity.EquipmentSlot.HEAD,
                net.minecraft.world.entity.EquipmentSlot.CHEST,
                net.minecraft.world.entity.EquipmentSlot.LEGS,
                net.minecraft.world.entity.EquipmentSlot.FEET}) {
            ItemStack st = p.getItemBySlot(slot);
            if (st.isEmpty()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(st.getItem()).getPath());
        }
        return sb.length() == 0 ? "(空)" : sb.toString();
    }

    /* ------------------------------------------------------ 方块交互 --- */

    /** 空手右键就有用的方块（门/拉杆/按钮/床/工作台/箱子…），按 Block 类型判断 */
    public static boolean isInteractable(BlockState st) {
        if (st == null) return false;
        Block b = st.getBlock();
        return b instanceof DoorBlock || b instanceof TrapDoorBlock
                || b instanceof FenceGateBlock || b instanceof ButtonBlock
                || b instanceof LeverBlock || b instanceof BedBlock
                || b instanceof CraftingTableBlock || b instanceof AbstractFurnaceBlock
                || b instanceof ChestBlock || b instanceof BarrelBlock
                || b instanceof NoteBlock || b instanceof BellBlock
                || b instanceof ComposterBlock || b instanceof BasePressurePlateBlock
                || b instanceof CampfireBlock || b instanceof AnvilBlock
                || b instanceof EnchantingTableBlock || b instanceof BrewingStandBlock;
    }

    /**
     * 对某个方块做一次"右键交互"（先用手上的物品，再空手重试）。
     *
     * 覆盖：门/活板门/栅栏门开关、按钮/拉杆、床、工作台、箱子/熔炉（会真的 openMenu）、
     * 音符盒、钟、堆肥桶、营火、铁砧、附魔台等 —— 只要原版 useItemOn 有动作就算成功。
     *
     * @return 原版真的"消费了这次交互"（看返回，不看方块有没有变）
     */
    public static boolean useBlock(ServerPlayer p, BlockPos pos, Direction face) {
        if (p == null || pos == null) return false;
        if (!canReach(p, pos)) {
            Log.info("[USE] 太远 " + pos.toShortString());
            return false;
        }
        try {
            ServerLevel level = (ServerLevel) p.level();
            Direction f = face == null ? Direction.UP : face;
            Vec3 hit = Vec3.atCenterOf(pos).add(
                    f.getStepX() * 0.5, f.getStepY() * 0.5, f.getStepZ() * 0.5);
            BlockHitResult bhr = new BlockHitResult(hit, f, pos, false);
            InteractionResult r = p.gameMode.useItemOn(p, level, p.getMainHandItem(),
                    InteractionHand.MAIN_HAND, bhr);
            if (!r.consumesAction()) {
                r = p.gameMode.useItemOn(p, level, ItemStack.EMPTY,
                        InteractionHand.MAIN_HAND, bhr);
            }
            Log.info("[USE] " + idAt(p.level(), pos) + " @ " + pos.toShortString()
                    + " face=" + f + " -> " + r);
            return r.consumesAction();
        } catch (Throwable t) {
            Log.warn("[USE] 交互失败 " + pos + "：" + t);
            return false;
        }
    }

    /** 数背包里 ID 以某后缀结尾的物品（羊毛任意颜色等） */
    public static int countItemEnding(ServerPlayer p, String suffix) {
        if (p == null) return 0;
        int n = 0;
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(st.getItem()).getPath();
            if (id.endsWith(suffix)) n += st.getCount();
        }
        return n;
    }

    /** 找物品槽（给 Farmer 的水桶兜底用） */
    public static int findItemSlotPublic(ServerPlayer p, String bareId) {
        if (p == null || bareId == null) return -1;
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && idOf(st).equals(bareId)) return i;
        }
        return -1;
    }

    /** 背包里任意木板总数 */
    public static int countAnyPlanks(ServerPlayer p) {
        int n = 0;
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (st.isEmpty()) continue;
            if (idOf(st).endsWith("_planks")) n += st.getCount();
        }
        return n;
    }

    /** 背包里任意原木总数 */
    public static int countAnyLogs(ServerPlayer p) {
        int n = 0;
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (st.isEmpty()) continue;
            if (idOf(st).endsWith("_log")) n += st.getCount();
        }
        return n;
    }

    /** 背包里某种总数量 */
    public static int countItemBare(ServerPlayer p, String bareId) {
        return Pickup.countItem(p, bareId);
    }

    /** 背包里第一种木板（id） */
    public static String firstAnyPlanks(ServerPlayer p) {
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (st.isEmpty()) continue;
            String id = idOf(st);
            if (id.endsWith("_planks")) return id;
        }
        return null;
    }

    /** 背包里第一种指定物品（id） */
    public static String firstItemBare(ServerPlayer p, String bareId) {
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            ItemStack st = p.getInventory().getItem(i);
            if (st.isEmpty()) continue;
            if (idOf(st).equals(bareId)) return bareId;
        }
        return null;
    }

    /** 最近的**另一个玩家**（排除假玩家自己），找不到 null */
    public static ServerPlayer nearestPlayer(ServerPlayer self, int radius) {
        if (self == null) return null;
        ServerPlayer best = null;
        double bd = (double) radius * radius;
        for (ServerPlayer o : ((ServerLevel) self.level()).players()) {
            if (o == self || o.isRemoved() || o.isDeadOrDying()) continue;
            double d = o.distanceToSqr(self);
            if (d <= bd) {
                bd = d;
                best = o;
            }
        }
        return best;
    }

    /** 转头/转身看向玩家（可观察的"注意到你"） */
    public static boolean facePlayer(ServerPlayer p, ServerPlayer target) {
        if (p == null || target == null) return false;
        try {
            p.lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.EYES,
                    target.getEyePosition());
            com.dshmc.server.ServerActions.holdLook(p, p.getYRot(), p.getXRot(), 500);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 用主手物品右键 clicked 的某个面（水桶/种子这类依赖 clickedPos+face 的物品） */
    public static boolean useItemOnBlock(ServerPlayer p, BlockPos clicked, Direction face) {
        if (p == null || clicked == null) return false;
        if (!canReach(p, clicked)) return false;
        try {
            ServerLevel level = (ServerLevel) p.level();
            Direction f = face == null ? Direction.UP : face;
            Vec3 hit = Vec3.atCenterOf(clicked).add(
                    f.getStepX() * 0.5, f.getStepY() * 0.5, f.getStepZ() * 0.5);
            BlockHitResult bhr = new BlockHitResult(hit, f, clicked, false);
            InteractionResult r = p.gameMode.useItemOn(p, level, p.getMainHandItem(),
                    InteractionHand.MAIN_HAND, bhr);
            Log.info("[USEITEM] clicked=" + idAt(p.level(), clicked) + "@"
                    + clicked.toShortString() + " face=" + f + " -> " + r);
            return r.consumesAction();
        } catch (Throwable t) {
            Log.warn("[USEITEM] 失败 " + clicked + "：" + t);
            return false;
        }
    }

    /** 空手右键（门/拉杆/按钮/床这类不需要手上物品的方块） */
    public static boolean useBlockEmptyHand(ServerPlayer p, BlockPos pos, Direction face) {
        if (p == null || pos == null) return false;
        if (!canReach(p, pos)) return false;
        try {
            ServerLevel level = (ServerLevel) p.level();
            Direction f = face == null ? Direction.UP : face;
            Vec3 hit = Vec3.atCenterOf(pos).add(
                    f.getStepX() * 0.5, f.getStepY() * 0.5, f.getStepZ() * 0.5);
            BlockHitResult bhr = new BlockHitResult(hit, f, pos, false);
            InteractionResult r = p.gameMode.useItemOn(p, level, ItemStack.EMPTY,
                    InteractionHand.MAIN_HAND, bhr);
            Log.info("[USE] (空手) " + idAt(p.level(), pos) + " @ " + pos.toShortString()
                    + " -> " + r);
            return r.consumesAction();
        } catch (Throwable t) {
            Log.warn("[USE] 空手交互失败 " + pos + "：" + t);
            return false;
        }
    }

    /** 附近可交互方块（给指令/调试/决策用），按距离排序 */
    public static List<BlockPos> interactablesNearby(ServerPlayer p, int radius) {
        List<BlockPos> out = new ArrayList<>();
        if (p == null) return out;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos base = p.blockPosition();
        for (BlockPos q : BlockPos.betweenClosed(base.offset(-radius, -3, -radius),
                base.offset(radius, 3, radius))) {
            if (isInteractable(level.getBlockState(q))) out.add(q.immutable());
        }
        out.sort(java.util.Comparator.comparingDouble(q -> q.distToCenterSqr(p.position())));
        return out;
    }

    /** 半径内最近的床（睡觉用） */
    public static BlockPos nearestBed(ServerPlayer p, int radius) {
        if (p == null) return null;
        ServerLevel level = (ServerLevel) p.level();
        BlockPos base = p.blockPosition();
        BlockPos best = null;
        double bd = Double.MAX_VALUE;
        for (BlockPos q : BlockPos.betweenClosed(base.offset(-radius, -3, -radius),
                base.offset(radius, 3, radius))) {
            if (!(level.getBlockState(q).getBlock() instanceof BedBlock)) continue;
            double d = q.distToCenterSqr(p.position());
            if (d < bd) {
                bd = d;
                best = q.immutable();
            }
        }
        return best;
    }

    /** 躺下睡觉（原版会处理"夜里睡、monster nearby 则拒绝"等规则） */
    public static boolean sleepInBed(ServerPlayer p, BlockPos bedPos) {
        if (p == null || bedPos == null) return false;
        if (!canReach(p, bedPos)) return false;
        try {
            if (!(p.level().getBlockState(bedPos).getBlock() instanceof BedBlock)) return false;
            if (p.isSleeping()) return true;
            p.startSleeping(bedPos);
            boolean ok = p.isSleeping();
            Log.info("[SLEEP] startSleeping " + bedPos.toShortString() + " -> " + ok);
            return ok;
        } catch (Throwable t) {
            Log.warn("[SLEEP] 睡觉失败：" + t);
            return false;
        }
    }

    private static String idAt(net.minecraft.world.level.Level level, BlockPos pos) {
        return BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).getPath();
    }

    /** 背包空槽数（"快满了"的判断用） */
    public static int emptySlots(ServerPlayer p) {
        if (p == null) return 0;
        var inv = p.getInventory();
        int empty = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).isEmpty()) empty++;
        }
        return empty;
    }

    /** 背包里"非保留、可存"的总件数（判断要不要跑一趟存箱） */
    public static int surplusCount(ServerPlayer p) {
        if (p == null) return 0;
        java.util.Map<String, Integer> keep = new java.util.HashMap<>();
        keep.put("oak_log", 8);
        keep.put("cobblestone", 16);
        keep.put("oak_planks", 8);
        keep.put("stick", 8);
        keep.put("coal", 8);
        keep.put("charcoal", 8);
        keep.put("crafting_table", 2);
        keep.put("furnace", 1);
        var inv = p.getInventory();
        java.util.Map<String, Integer> counts = new java.util.HashMap<>();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            counts.merge(idOf(st), st.getCount(), Integer::sum);
        }
        int n = 0;
        for (var e : counts.entrySet()) {
            if (isKeepAlways(e.getKey())) continue;
            n += Math.max(0, e.getValue() - keep.getOrDefault(e.getKey(), 0));
        }
        return n;
    }

    /** 容器内容摘要（指令 debug 用） */
    /** 容器内容汇总：itemId -> 数量（用于 /dshmc stock 与"家里库存"M1 判据）。 */
    public static java.util.Map<String, Integer> stockSummary(ServerPlayer p, BlockPos pos) {
        java.util.Map<String, Integer> out = new java.util.LinkedHashMap<>();
        if (p == null || pos == null) return out;
        ServerLevel level = (ServerLevel) p.level();
        if (!(level.getBlockEntity(pos) instanceof net.minecraft.world.Container c)) return out;
        for (int i = 0; i < c.getContainerSize(); i++) {
            net.minecraft.world.item.ItemStack s = c.getItem(i);
            if (s.isEmpty()) continue;
            String id = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(s.getItem()).getPath();
            out.merge(id, s.getCount(), Integer::sum);
        }
        return out;
    }

    public static List<String> listContainer(ServerPlayer p, BlockPos pos) {
        List<String> out = new ArrayList<>();
        Container c = containerAt(p, pos);
        if (c == null) return out;
        for (int i = 0; i < c.getContainerSize(); i++) {
            ItemStack st = c.getItem(i);
            if (st.isEmpty()) continue;
            out.add(i + ":" + BuiltInRegistries.ITEM.getKey(st.getItem()).getPath()
                    + " x" + st.getCount());
        }
        return out;
    }

    private static Container containerAt(ServerPlayer p, BlockPos pos) {
        if (p == null || pos == null) return null;
        BlockEntity be = p.level().getBlockEntity(pos);
        return be instanceof Container c ? c : null;
    }

    /* ---------------------------------------------------------- 熔炉 --- */

    /**
     * 给最近的熔炉加料：能烧的放进输入槽、燃料放进燃料槽。
     *
     * @return 实际放进去的数量之和（0 = 没加成）
     */
    public static int furnacePut(ServerPlayer p, String item, int n) {
        BlockPos pos = nearestFurnace(p, 8);
        if (pos == null) {
            Log.info("[FURNACE] 附近没有熔炉");
            return 0;
        }
        if (!canReach(p, pos)) {
            Log.info("[FURNACE] 太远，够不着 " + pos);
            return 0;
        }
        BlockEntity be = p.level().getBlockEntity(pos);
        if (!(be instanceof AbstractFurnaceBlockEntity furnace)) return 0;
        ServerLevel level = (ServerLevel) p.level();
        int moved = 0;

        // 输入槽：只放真的能烧的
        ItemStack input = furnace.getItem(0);
        String want = item;
        if (want == null || want.isBlank()) {
            // 没指定就找背包里第一个可烧的
            want = firstSmeltable(p, level);
            if (want == null) {
                Log.info("[FURNACE] 背包里没有可烧的东西");
                return 0;
            }
        }
        if (input.isEmpty() || idOf(input).equals(want)) {
            moved += moveInto(p, furnace, 0, want, n);
        }

        // 燃料槽：没燃料就补
        if (furnace.getItem(1).isEmpty()) {
            for (String fuel : FUELS) {
                if (moveInto(p, furnace, 1, fuel, 1) > 0) break;
            }
        }
        Log.info("[FURNACE] put " + want + " x" + moved + " @ " + pos.toShortString()
                + " input=" + idOf(furnace.getItem(0)) + " fuel=" + idOf(furnace.getItem(1)));
        return moved;
    }

    /** 从最近的熔炉产物槽取走（只取指定物品） */
    public static int furnaceTake(ServerPlayer p, String item, int n) {
        BlockPos pos = nearestFurnace(p, 8);
        if (pos == null) return 0;
        if (!canReach(p, pos)) return 0;
        BlockEntity be = p.level().getBlockEntity(pos);
        if (!(be instanceof AbstractFurnaceBlockEntity f)) return 0;
        ItemStack out = f.getItem(2);
        if (out.isEmpty()) return 0;
        if (item != null && !item.isBlank() && !idOf(out).equals(item)) return 0;
        int take = Math.min(n <= 0 ? out.getCount() : n, out.getCount());
        ItemStack copy = out.copyWithCount(take);
        if (!p.getInventory().add(copy)) return 0;
        out.shrink(take);
        f.setItem(2, out.isEmpty() ? ItemStack.EMPTY : out);
        Log.info("[FURNACE] take " + idOf(copy) + " x" + take);
        return take;
    }

    /** 按坐标取熔炉产物（调试/selftest；不走"最近熔炉"扫描） */
    public static int furnaceTakeAt(ServerPlayer p, BlockPos pos, String item, int n) {
        if (p == null || pos == null) return 0;
        if (!canReach(p, pos)) return 0;
        BlockEntity be = p.level().getBlockEntity(pos);
        if (!(be instanceof AbstractFurnaceBlockEntity f)) return 0;
        ItemStack out = f.getItem(2);
        if (out.isEmpty()) return 0;
        if (item != null && !item.isBlank() && !idOf(out).equals(item)) return 0;
        int take = Math.min(n <= 0 ? out.getCount() : n, out.getCount());
        ItemStack copy = out.copyWithCount(take);
        if (!p.getInventory().add(copy)) return 0;
        out.shrink(take);
        f.setItem(2, out.isEmpty() ? ItemStack.EMPTY : out);
        Log.info("[FURNACE] take(at) " + idOf(copy) + " x" + take);
        return take;
    }

    /** 按坐标描述熔炉状态 */
    public static String furnaceStatusAt(ServerPlayer p, BlockPos pos) {
        if (p == null || pos == null) return "没有熔炉";
        BlockEntity be = p.level().getBlockEntity(pos);
        if (!(be instanceof AbstractFurnaceBlockEntity f)) return "没有熔炉";
        return "输入=" + describe(f.getItem(0)) + " 燃料=" + describe(f.getItem(1))
                + " 产物=" + describe(f.getItem(2));
    }

    /** 熔炉状态描述（给指令看） */
    public static String furnaceStatus(ServerPlayer p) {
        BlockPos pos = nearestFurnace(p, 8);
        if (pos == null) return "附近没有熔炉";
        BlockEntity be = p.level().getBlockEntity(pos);
        if (!(be instanceof AbstractFurnaceBlockEntity f)) return "不是熔炉";
        return "输入=" + describe(f.getItem(0)) + " 燃料=" + describe(f.getItem(1))
                + " 产物=" + describe(f.getItem(2));
    }

    /** 最近熔炉的坐标（指令/记忆用） */
    public static BlockPos nearestFurnacePos(ServerPlayer p, int radius) {
        return nearestFurnace(p, radius);
    }

    private static BlockPos nearestFurnace(ServerPlayer p, int radius) {
        ServerLevel level = (ServerLevel) p.level();
        BlockPos base = p.blockPosition();
        BlockPos best = null;
        double bd = 1e9;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -3; dy <= 3; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos q = base.offset(dx, dy, dz);
                    if (!(level.getBlockEntity(q) instanceof AbstractFurnaceBlockEntity)) continue;
                    double d = q.distToCenterSqr(p.position());
                    if (d < bd) {
                        bd = d;
                        best = q;
                    }
                }
            }
        }
        return best;
    }

    /** 把背包里的 item 移到容器指定槽 */
    private static int moveInto(ServerPlayer p, Container c, int slot, String item, int n) {
        ItemStack dest = c.getItem(slot);
        if (!dest.isEmpty() && !idOf(dest).equals(item)) return 0;
        int room = dest.isEmpty() ? 64 : dest.getMaxStackSize() - dest.getCount();
        if (room <= 0) return 0;
        int want = Math.min(n <= 0 ? 1 : n, room);
        var inv = p.getInventory();
        int moved = 0;
        for (int i = 0; i < inv.getContainerSize() && moved < want; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty() || !idOf(st).equals(item)) continue;
            int take = Math.min(want - moved, st.getCount());
            if (dest.isEmpty()) {
                c.setItem(slot, st.copyWithCount(take));
                dest = c.getItem(slot);
            } else {
                dest.grow(take);
                c.setItem(slot, dest);
            }
            st.shrink(take);
            if (st.isEmpty()) inv.setItem(i, ItemStack.EMPTY);
            moved += take;
        }
        return moved;
    }

    private static String firstSmeltable(ServerPlayer p, ServerLevel level) {
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            if (level.getRecipeManager()
                    .getRecipeFor(RecipeType.SMELTING, new net.minecraft.world.item.crafting.SingleRecipeInput(st), level)
                    .isPresent()) {
                return idOf(st);
            }
        }
        return null;
    }

    private static int findItemSlot(ServerPlayer p, String bareId) {
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && idOf(st).equals(bareId)) return i;
        }
        return -1;
    }

    /** 把背包 slot 的物品换到主手，返回是否成功 */
    private static boolean holdItem(ServerPlayer p, int slot) {
        var inv = p.getInventory();
        int hotbar = inv.selected;
        if (slot >= 0 && slot < 9) {
            inv.selected = slot;
            return true;
        }
        ItemStack target = inv.getItem(slot);
        if (target.isEmpty()) return false;
        // 找快捷栏空位，没有就换
        for (int h = 0; h < 9; h++) {
            if (inv.getItem(h).isEmpty()) {
                inv.setItem(h, target.copy());
                inv.setItem(slot, ItemStack.EMPTY);
                inv.selected = h;
                return true;
            }
        }
        ItemStack old = inv.getItem(hotbar);
        inv.setItem(hotbar, target.copy());
        inv.setItem(slot, old);
        inv.selected = hotbar;
        return true;
    }

    private static String idOf(ItemStack st) {
        return st.isEmpty() ? "empty" : BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
    }

    private static String describe(ItemStack st) {
        return st.isEmpty() ? "-" : idOf(st) + " x" + st.getCount();
    }
}
