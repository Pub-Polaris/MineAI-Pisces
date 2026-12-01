package com.dshmc.server;

import com.dshmc.bridge.Log;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;

/**
 * 人类式露天基地：大箱子 + 熔炉 + 床 + 工作台（新版加篝火）。
 *
 * 用户口径（2026-12-02）：人类不会盖要塞，但会在露天摆一套"基地设施"。这里就做这个：
 *   · 两块相邻箱子 → 大箱子
 *   · 熔炉、工作台、床、篝火（有的话）
 *   · 材料不够就先合成缺的（木板/圆石/原木+木棍+煤）
 * 不搭墙、不盖顶，只在 home 附近找平地摆开；完成后把 home 设成基地中心。
 */
public final class BaseCamp {

    private BaseCamp() {}

    private static final BaseCamp INSTANCE = new BaseCamp();

    public static BaseCamp get() {
        return INSTANCE;
    }

    private record Spot(String kind, String item, BlockPos pos) {}

    private boolean busy = false;
    private final List<Spot> spots = new ArrayList<>();
    private int idx = 0;
    private int placed = 0;
    private BlockPos center = null;
    private long deadline = 0;
    private String lastError = null;

    public boolean isBusy() { return busy; }

    public int statsPlaced() { return placed; }

    public String status() {
        if (!busy) return "空闲" + (lastError == null ? "" : "（上次：" + lastError + "）");
        return "搭基地 已放=" + placed + " 进度=" + idx + "/" + spots.size();
    }

    public void reset() {
        busy = false;
        spots.clear();
        idx = 0;
        deadline = 0;
        lastError = null;
    }

    public void stop(ServerPlayer p) {
        if (busy) Log.info("[CAMP] 中止：" + status());
        reset();
        if (p != null) ServerActions.stop(p);
    }

    /* ---------- 材料检查（给维护决策一个只读判据） ---------- */

    public static int planks(ServerPlayer p) {
        int n = 0;
        for (String s : new String[]{"oak_planks", "spruce_planks", "birch_planks",
                "jungle_planks", "acacia_planks", "dark_oak_planks", "mangrove_planks",
                "cherry_planks", "bamboo_planks", "crimson_planks", "warped_planks"}) {
            n += ServerInteract.countItemBare(p, s);
        }
        return n;
    }

    private static String bedItemStatic(ServerPlayer p) {
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            var st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(st.getItem()).getPath();
            if (id.endsWith("_bed")) return id;
        }
        return null;
    }

    /** 现在能不能搭（材料或现成物品够 3 样以上） */
    public static boolean canBuild(ServerPlayer p) {
        int stations = 0;
        if (ServerInteract.countItemBare(p, "chest") >= 2 || planks(p) >= 16) stations++;
        if (ServerInteract.countItemBare(p, "furnace") >= 1
                || ServerInteract.countItemBare(p, "cobblestone") >= 8) stations++;
        if (ServerInteract.countItemBare(p, "crafting_table") >= 1 || planks(p) >= 4) stations++;
        if (bedItemStatic(p) != null || (wool(p) >= 3 && planks(p) >= 3)) stations++;
        if (ServerInteract.countItemBare(p, "campfire") >= 1) stations++;
        return stations >= 3;
    }

    /** 把缺的设施合成出来（合成失败不致命） */
    private void craftMissing(ServerPlayer p) {
        try {
            var server = p.getServer();
            if (server == null) return;
            int chests = ServerInteract.countItemBare(p, "chest");
            if (chests < 2 && planks(p) >= 8 * (2 - chests)) {
                com.dshmc.bridge.ServerCraft.craft(server, p, "chest", 2 - chests);
            }
            if (ServerInteract.countItemBare(p, "furnace") < 1
                    && ServerInteract.countItemBare(p, "cobblestone") >= 8) {
                com.dshmc.bridge.ServerCraft.craft(server, p, "furnace", 1);
            }
            if (ServerInteract.countItemBare(p, "crafting_table") < 1 && planks(p) >= 4) {
                com.dshmc.bridge.ServerCraft.craft(server, p, "crafting_table", 1);
            }
            if (bedItem(p) == null && wool(p) >= 3 && planks(p) >= 3) {
                com.dshmc.bridge.ServerCraft.craftWithDeps(server, p, "bed", 1);
            }
            if (ServerInteract.countItemBare(p, "campfire") < 1
                    && ServerInteract.countItemBare(p, "oak_log") >= 3
                    && ServerInteract.countItemBare(p, "stick") >= 3
                    && (ServerInteract.countItemBare(p, "coal") >= 1
                        || ServerInteract.countItemBare(p, "charcoal") >= 1)) {
                com.dshmc.bridge.ServerCraft.craft(server, p, "campfire", 1);
            }
        } catch (Throwable t) {
            lastError = "craft: " + t;
        }
    }

    /* ---------- 选址 ---------- */

    private static BlockPos findGround(ServerLevel level, BlockPos around, int dx, int dz) {
        BlockPos rough = around.offset(dx, 0, dz);
        try {
            return com.dshmc.bridge.AStar.findFeet(
                    (x, y, z) -> ServerActions.idAt(level, new BlockPos(x, y, z)),
                    rough.getX(), rough.getZ(), around.getY());
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean openAt(ServerLevel level, BlockPos pos) {
        return "air".equals(ServerActions.idAt(level, pos))
                && "air".equals(ServerActions.idAt(level, pos.above()))
                && level.getBlockState(pos.below()).isSolid();
    }

    private String bedItem(ServerPlayer p) {
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            var st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(st.getItem()).getPath();
            if (id.endsWith("_bed")) return id;
        }
        return null;
    }

    /** 背包里的羊毛总数（任意颜色） */
    private static int wool(ServerPlayer p) {
        int n = 0;
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            var st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(st.getItem()).getPath();
            if (id.endsWith("_wool")) n += st.getCount();
        }
        return n;
    }

    /** 打算摆什么（只读，供维护决策/状态用） */
    public static boolean stationsNear(ServerLevel level, BlockPos home, int radius) {
        int found = 0;
        for (int dx = -radius; dx <= radius && found < 4; dx++) {
            for (int dz = -radius; dz <= radius && found < 4; dz++) {
                for (int dy = -2; dy <= 2; dy++) {
                    String id = ServerActions.idAt(level, home.offset(dx, dy, dz));
                    if (id.equals("chest") || id.equals("furnace")
                            || id.equals("crafting_table") || id.contains("bed")
                            || id.equals("campfire")) {
                        found++;
                        break;
                    }
                }
            }
        }
        return found >= 4;
    }

    /** 已经摆过、但现在设施缺了 → 需要补 */
    public static boolean repairNeeded(ServerPlayer p) {
        if (p == null) return false;
        var anchor = com.dshmc.brain.MotiveStore.get().homeAnchor();
        if (anchor == null) return false;
        var level = (ServerLevel) p.level();
        BlockPos home = new BlockPos(anchor.x(), anchor.y(), anchor.z());
        return com.dshmc.brain.Memory.get().campBuilt()
                && !stationsNear(level, home, 6);
    }

    public boolean start(ServerPlayer p) {
        if (busy || p == null) return false;
        try {
            ServerLevel level = (ServerLevel) p.level();
            craftMissing(p);
            BlockPos base = p.blockPosition();
            spots.clear();
            // 大箱子：两块相邻
            if (ServerInteract.countItemBare(p, "chest") >= 2) {
                BlockPos c1 = findGround(level, base, 2, 0);
                BlockPos c2 = findGround(level, base, 3, 0);
                if (c1 != null && openAt(level, c1)) spots.add(new Spot("chest", "chest", c1));
                if (c2 != null && openAt(level, c2)) spots.add(new Spot("chest", "chest", c2));
            }
            if (ServerInteract.countItemBare(p, "furnace") > 0) {
                BlockPos b = findGround(level, base, -2, 0);
                if (b != null && openAt(level, b)) spots.add(new Spot("furnace", "furnace", b));
            }
            if (ServerInteract.countItemBare(p, "crafting_table") > 0) {
                BlockPos b = findGround(level, base, 0, 2);
                if (b != null && openAt(level, b)) {
                    spots.add(new Spot("crafting_table", "crafting_table", b));
                }
            }
            String bed = bedItem(p);
            if (bed != null) {
                BlockPos b = findGround(level, base, 2, 2);
                if (b != null && openAt(level, b)) {
                    spots.add(new Spot("bed", bed, b));
                }
            }
            if (ServerInteract.countItemBare(p, "campfire") > 0) {
                BlockPos b = findGround(level, base, -2, 2);
                if (b != null && openAt(level, b)) {
                    spots.add(new Spot("campfire", "campfire", b));
                }
            }
            if (spots.size() < 3) {
                lastError = "位置/材料不足（只有 " + spots.size() + " 个点）";
                return false;
            }
            center = base;
            idx = 0;
            placed = 0;
            deadline = System.currentTimeMillis() + 180_000;
            busy = true;
            ServerActions.stop(p);
            Log.info("[CAMP] 开始搭露天基地 中心=" + base.toShortString()
                    + " 设施=" + spots.size());
            return true;
        } catch (Throwable t) {
            lastError = String.valueOf(t);
            return false;
        }
    }

    private static boolean isPlaced(ServerLevel level, Spot s) {
        String id = ServerActions.idAt(level, s.pos());
        if ("bed".equals(s.kind())) return id.contains("bed");
        return id.equals(s.kind());
    }

    public void tick(ServerPlayer p) {
        if (!busy || p == null) return;
        try {
            long now = System.currentTimeMillis();
            if (now > deadline || idx >= spots.size()) {
                finish(p);
                return;
            }
            Spot s = spots.get(idx);
            ServerLevel level = (ServerLevel) p.level();
            if (isPlaced(level, s)) {
                idx++;
                return;
            }
            if (ServerInteract.countItemBare(p, s.item()) < 1) {
                lastError = "缺 " + s.item();
                idx++;
                return;
            }
            if (!ServerInteract.canReach(p, s.pos())) {
                if (!ServerActions.walkTo(p, s.pos().getX(), s.pos().getY(),
                        s.pos().getZ(), 96, 30)) {
                    idx++;
                }
                return;
            }
            ServerInteract.holdBlock(p, s.item());
            boolean ok = ServerActions.place(p, s.pos(), Direction.UP);
            if (ok || isPlaced(level, s)) {
                placed++;
            } else {
                lastError = "place-failed " + s.kind();
            }
            idx++;
        } catch (Throwable t) {
            Log.warn("[CAMP] tick 异常：" + t);
            lastError = String.valueOf(t);
            reset();
        }
    }

    private void finish(ServerPlayer p) {
        Log.info("[CAMP] 收工：已放 " + placed + "/" + spots.size()
                + (lastError == null ? "" : "（" + lastError + "）"));
        if (center != null && placed >= 3) {
            try {
                com.dshmc.brain.Memory.get().setCampBuilt(true);
                com.dshmc.brain.MotiveStore.get().setHome(
                        center.getX(), center.getY(), center.getZ());
                Log.info("[CAMP] home 设为基地中心 " + center.toShortString());
            } catch (Throwable ignored) {
            }
        }
        reset();
    }
}
