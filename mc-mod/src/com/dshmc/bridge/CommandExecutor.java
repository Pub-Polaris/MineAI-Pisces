package com.dshmc.bridge;

import com.google.gson.JsonObject;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * 客户端命令执行器。
 *
 * 🔴 移动和挖掘**交给 Baritone**，但**不通过它的 Java API**。
 *
 * 为什么不用 Java API：NeoForge 1.21.1 里各 mod 是独立的 JPMS 模块，
 * 我们的 mod 拿不到 baritone.api.* 的类（NoClassDefFoundError），
 * 而且这个失败会把整个 CommandExecutor 的类验证带崩 —— 连 ping 都不响。
 *
 * 可行且零耦合的做法：Baritone 自己 mixin 了 ClientPacketListener（MixinClientPlayNetHandler），
 * 会拦截**以 # 开头的聊天**当作指令，不会真的发到服务器。
 * 所以我们只是"替玩家打一行字"，剩下全交给它。
 */
public final class CommandExecutor {

    private CommandExecutor() {}

    private static boolean wantJump = false;
    private static long jumpPressUntil = 0;
    private static long nextJumpAllowed = 0;
    private static String lookTargetPlayer = null;

    /** Baritone 存在吗（用 FML 的 ModList 判断，避免碰它的类） */
    private static Boolean baritoneLoaded = null;

    private static boolean hasBaritone() {
        if (baritoneLoaded != null) return baritoneLoaded;
        try {
            baritoneLoaded = net.neoforged.fml.ModList.get().isLoaded("baritoe");
        } catch (Throwable t) {
            baritoneLoaded = false;
        }
        return baritoneLoaded;
    }

    /** 单人世界里窗口失焦会暂停整个世界 → 机器人被冻住 */
    private static final boolean KEEP_RUNNING =
            Boolean.parseBoolean(System.getProperty("dshmc.keepRunning", "false"));

    /* -------------------------------------------------- Baritone 一次性设置 --- */

    /**
     * 人类化配置。第一次进世界后逐条下发（一条一个 tick 组，太快会被吞）。
     *
     * 关键的是 `freeLook false` —— 让**头跟着行进方向转**，
     * 否则角色会"横着走"（身体走、视线不变），一眼就看出是脚本。
     */
    private static final String[] HUMAN_SETTINGS = {
        "set freeLook false",              // 头朝行进方向
        "set legitMine true",              // 只挖看得见的
        "set legitMineIncludeDiagonals true",
        "set allowPlace false",            // 不搭桥/不垫脚
        "set allowSprint true",
        "set maxFallHeightNoWater 3",      // 真人不跳深坑
"set blockReachDistance 4.5",
        "set renderPath false",            // 不画路径线 —— 渲染路径很吃帧
        "set renderGoal false",
        "set renderSelection false",
"set renderGoalAnimated false",
        // 🔴 视角发抖的三个来源：默认没开平滑 + 加了随机抖动。
        //    smoothLook 让转头有过渡，randomLooking 归零去掉抖动。
        "set smoothLook true",
        "set smoothLookTicks 8",
        "set randomLooking 0",
        "set blockFreeLook false",
    };

    private static int settingsIndex = -1;
    private static long nextSettingsAt = 0;

    /** 上一次下发的挖掘指令（去重用） */
    private static String lastMineKey = null;
private static long lastMineAt = 0;

/** 远程服务器合成状态机（配方书摆料 → 点结果格） */
    private static net.minecraft.world.item.crafting.RecipeHolder<?> rbRecipe = null;
    private static String rbItem = null;
    private static int rbStage = 0;
    private static long rbAt = 0;
    private static int rbCount = 1;

/** 自卫：最近怪很多次攻击我们却不还手，这里加一个最基础的反射 */
    private static long nextAttackAt = 0;

/* ---------------- 自写 A* 寻路状态（没有 Baritone 时用） ---------------- */
    private static BlockPos navTarget = null;
    private static java.util.List<BlockPos> navPath = java.util.Collections.emptyList();
    private static int navIndex = 0;
    private static long navNextPlanAt = 0;
    private static boolean navStuck = false;
    private static String followTarget = null;
    private static long navDebugAt = 0;
    private static long navLastPos = 0;
    private static long navLastMoveAt = 0;
    private static BlockPos navDigPos = null;
    /** 连续"路通了还是不动"的次数；两次就重规划 */
    private static int navStuckJumps = 0;
    private static int navRepaths = 0;
    private static long navNodeKey = 0;
    private static long navNodeSince = 0;
    /** 放弃后冷静期：这段时间内不再规划，避免每 tick 重新放弃+刷日志 */
    private static long navGiveUpAt = 0;

    /* ---------------- 无 Baritone 的挖掘作业 ---------------- */
    private static java.util.List<String> mineWants = null;   // 要挖的方块（支持 * 通配）
    private static int mineWantCount = 0;                     // 还要多挖几个
    private static int mineHaveAtStart = 0;                   // 开始时背包里已有多少
    private static BlockPos mineTargetPos = null;             // 当前锁定的方块
    private static long mineGiveUpAt = 0;
    private static long mineStallAt = 0;
private static double mineLastDist = 1e9;
    private static long digDebugAt = 0;
    /** 挖碎之后要过去捡的位置 */
    private static BlockPos mineCollectTo = null;
    private static long mineCollectUntil = 0;
    /** 搜索半径：找不到就由插件逐步放大 */
private static int mineRadius = 24;

    /* ---------------- 自救：挖台阶往上爬 ---------------- */
    private static boolean surfaceActive = false;
    private static int surfaceDir = 0;
    private static long surfaceUntil = 0;
    private static BlockPos surfaceDigA = null;
    private static BlockPos surfaceDigB = null;
    /** 挖不到的方块（树上够不到的那些）——不拉黑会一直重选同一个，死循环 */
    private static final java.util.Set<Long> mineBlacklist = new java.util.HashSet<>();
    private static long followUntil = 0;

    /** 死亡后自动重生的节流 */
    private static long lastRespawnAt = 0;

    /** 空闲检测：任务做完要清掉 Baritone 的寻路状态，否则它会一直保持路径 */
    private static long lastPosHash = 0;
    private static long lastMoveAt = 0;
    private static long lastIdleStopAt = 0;

    private static void applyHumanSettings(LocalPlayer p, long now) {
        if (settingsIndex < 0) {
            if (!hasBaritone()) {
                settingsIndex = HUMAN_SETTINGS.length; // 没有 Baritone 就别试了
                return;
            }
            settingsIndex = 0;
            nextSettingsAt = now + 1500;
            return;
        }
        if (settingsIndex >= HUMAN_SETTINGS.length || now < nextSettingsAt) return;
        JsonObject dummy = new JsonObject();
        baritoneChat(p, HUMAN_SETTINGS[settingsIndex], dummy);
        Log.info("Baritone 设置：" + HUMAN_SETTINGS[settingsIndex]);
        settingsIndex++;
        nextSettingsAt = now + 500;
    }

    /* ------------------------------------------------------------------ tick --- */

    public static void tick(Minecraft mc) {
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) {
            releaseAll(mc);
            return;
        }
long now = System.currentTimeMillis();
        if (KEEP_RUNNING && mc.isLocalServer() && mc.isPaused()) {
            mc.pauseGame(false);
        }
        // 🔴 死了要自己重生：真人会点"重生"按钮，但脚本不会 ——
        //    曾经因为这一条，角色被打死后永久卡在死亡界面，
        //    之后所有指令都"看不到实体、做不了事"，排查了很久。
        if (KEEP_RUNNING && p.isDeadOrDying() && now - lastRespawnAt > 3000) {
            lastRespawnAt = now;
            try {
                mc.setScreen(null);
                p.respawn();
                Log.info("角色死亡 → 自动重生");
            } catch (Throwable t) {
                Log.warn("自动重生失败: " + t);
            }
        }
        applyHumanSettings(p, now);
        idleStopChecker(mc, p, now);
applyDig(mc, p, now);
        applySurface(mc, p, now);
        applyNav(mc, p, now);
        selfDefense(mc, p, now);
        applyRecipeBookCraft(mc, p, now);
        applyLookAtPlayer(mc, p);
        if (jumpPressUntil > 0 && now >= jumpPressUntil) {
            setKey(mc.options.keyJump, false);
            jumpPressUntil = 0;
            wantJump = false;
        }
        // 游戏内下发的任务（!mine stone 16 这类）
        String task;
        while ((task = ServerEvents.pollTask()) != null) {
            try {
                runChatTask(mc, p, task);
            } catch (Throwable t) {
                Log.error("执行游戏内任务失败: " + task, t);
            }
        }
    }

    /**
     * 把一行游戏内指令（"!" 后面那段）翻译成 Baritone 聊天指令。
     * 支持：mine <方块> [数量] / goto <x> [y] <z> / follow <玩家> / come [玩家] / stop
     * 其它内容原样透传给 Baritone（它自己会给出错误提示）。
     */
    private static void runChatTask(Minecraft mc, LocalPlayer p, String line) {
        JsonObject dummy = new JsonObject();
        String[] parts = line.trim().split("\\s+");
        if (parts.length == 0) return;
        String head = parts[0].toLowerCase();
        switch (head) {
            case "mine" -> {
                if (parts.length < 2) {
                    baritoneChat(p, "help mine", dummy);
                    return;
                }
                int count = 0;
                String block = parts[1];
                // 允许 "mine stone 16" 和 "mine 16 stone" 两种写法
                if (parts.length >= 3) {
                    try {
                        count = Integer.parseInt(parts[2]);
                    } catch (NumberFormatException ignored) {
                        try {
                            count = Integer.parseInt(parts[1]);
                            block = parts[2];
                        } catch (NumberFormatException ignored2) {
                            // 两个都不是数字 → 当作多个方块，忽略数量
                        }
                    }
                }
                baritoneMine(p, block, count, dummy);
            }
            case "goto" -> {
                if (parts.length < 3) {
                    baritoneChat(p, "help goto", dummy);
                    return;
                }
                baritoneChat(p, "goto " + String.join(" ", java.util.Arrays.copyOfRange(parts, 1, parts.length)), dummy);
            }
            case "follow" -> {
                if (parts.length < 2) {
                    baritoneChat(p, "help follow", dummy);
                    return;
                }
                baritoneChat(p, "follow " + parts[1], dummy);
            }
            case "come" -> {
                String who = parts.length >= 2 ? parts[1] : "";
                var target = mc.level.players().stream()
                        .filter(pl -> pl != p && (who.isEmpty()
                                || pl.getName().getString().equalsIgnoreCase(who)))
                        .findFirst();
                if (target.isEmpty()) {
                    Log.warn("come：找不到玩家 " + who);
                    return;
                }
                var pos = target.get().blockPosition();
                baritoneChat(p, "goto " + pos.getX() + " " + pos.getY() + " " + pos.getZ(), dummy);
            }
            case "stop" -> {
                baritoneChat(p, "stop", dummy);
                releaseAll(mc);
            }
            default -> baritoneChat(p, line, dummy);
        }
    }

    private static void releaseAll(Minecraft mc) {
        for (KeyMapping k : new KeyMapping[]{
                mc.options.keyUp, mc.options.keyDown, mc.options.keyLeft, mc.options.keyRight,
                mc.options.keyJump, mc.options.keySprint, mc.options.keyShift}) {
            setKey(k, false);
        }
        lookTargetPlayer = null;
    }

    private static void setKey(KeyMapping km, boolean down) {
        try {
            km.setDown(down);
        } catch (Throwable ignored) {
        }
    }

    private static void applyLookAtPlayer(Minecraft mc, LocalPlayer p) {
        if (lookTargetPlayer == null) return;
        var target = mc.level.players().stream()
                .filter(e -> e != p && lookTargetPlayer.equalsIgnoreCase(e.getName().getString()))
                .findFirst();
        if (target.isEmpty()) {
            lookTargetPlayer = null;
            return;
        }
        Vec3 t = target.get().getEyePosition();
        Vec3 eye = p.getEyePosition();
        double dx = t.x - eye.x;
        double dy = t.y - eye.y;
        double dz = t.z - eye.z;
        double flat = Math.sqrt(dx * dx + dz * dz);
        p.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
        p.setYHeadRot(p.getYRot());
        p.setXRot((float) -Math.toDegrees(Math.atan2(dy, flat)));
    }

    /* ------------------------------------------------------- Baritone 指令投递 --- */

    /**
     * 把我们的方块简写展开成真实方块 id 列表。
     *
     * 🔴 1.13+ 里没有叫 "log" 的方块（是 oak_log / birch_log …），
     *    Baritone 解析不了简写，必须展开。
     */
    private static java.util.List<String> resolveBlocks(String want) {
        String w = want == null ? "" : want.replace("minecraft:", "");
        if (w.isEmpty()) return java.util.List.of("oak_log");
        if ("log".equals(w) || "logs".equals(w) || "wood".equals(w)) {
            return java.util.List.of("oak_log", "birch_log", "spruce_log", "jungle_log",
                    "acacia_log", "dark_oak_log", "mangrove_log", "cherry_log", "pale_oak_log");
        }
        if ("stone".equals(w)) {
            return java.util.List.of("stone", "cobblestone", "deepslate", "andesite",
                    "diorite", "granite", "tuff", "calcite");
        }
        if ("dirt".equals(w)) {
            return java.util.List.of("dirt", "grass_block", "coarse_dirt", "podzol");
        }
        return java.util.List.of(w);
    }

    /** 背包里这些方块的掉落物总数（Baritone 的 count 是"想要拥有多少"，要加基数） */
    private static int countHeld(LocalPlayer p, java.util.List<String> blockIds) {
        java.util.Set<String> dropNames = new java.util.HashSet<>();
        for (String id : blockIds) {
            var blk = BuiltInRegistries.BLOCK.get(
                    net.minecraft.resources.ResourceLocation.parse("minecraft:" + id));
            if (blk == null) continue;
            String path = BuiltInRegistries.BLOCK.getKey(blk).getPath();
            dropNames.add(path);
            // 方块 → 掉落物的常见映射（原木/石头类同名，深层矿不同名）
            if (path.endsWith("_ore") || path.equals("deepslate")) dropNames.add(path.replace("deepslate", "cobbled_deepslate"));
            if (path.equals("grass_block")) dropNames.add("dirt");
        }
        int n = 0;
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            var st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
            if (dropNames.contains(id)) n += st.getCount();
        }
        return n;
    }

    /**
     * 投递挖掘任务：`#mine <想要拥有总数> <方块...>`
     * 注意数量在前 —— Baritone 的语法是 `mine <quantity> <blocks...>`。
     */
    private static void baritoneMine(LocalPlayer p, String want, int extraCount, JsonObject out) {
        java.util.List<String> blocks = resolveBlocks(want);
        // 🔴 Baritone 的 mine 最多接受 7 个方块名（第 8 个会报
        //    "Error at argument #N: Expected ForBlockOptionalMeta"），所以截断。
        if (blocks.size() > 7) blocks = blocks.subList(0, 7);

        // 🔴 去重：决策机每轮都会重新下发"挖木头"，
        //    如果每次都发 #mine 就会**把 Baritone 正在跑的挖掘进程重启**，
        //    结果它永远挖不完（反复规划）。同一组方块 8 秒内只发一次。
        String key = String.join(",", blocks);
        long now = System.currentTimeMillis();
        if (key.equals(lastMineKey) && now - lastMineAt < 8000) {
            out.addProperty("ok", true);
            out.addProperty("debounced", true);
            out.addProperty("blocks", key);
            return;
        }
        lastMineKey = key;
        lastMineAt = now;

        int total = extraCount > 0 ? countHeld(p, blocks) + extraCount : 0;
        StringBuilder sb = new StringBuilder("mine ");
        if (total > 0) sb.append(total).append(' ');
        sb.append(key.replace(",", " "));
        baritoneChat(p, sb.toString(), out);
        out.addProperty("blocks", key);
        if (total > 0) out.addProperty("targetTotal", total);
    }

    /**
     * 用聊天把指令交给 Baritone。
     * Baritone 的混合类会拦下 `#` 开头的消息，不会真的发到服务器。
     */
    /* ---------------------------------------------------- 自写 A*（无 Baritone 时）--- */

    /**
     * 设置导航目标的**唯一入口**。
     *
     * 🔴 为什么必须统一：导航有 5 个计时器状态（navNodeSince / navNodeKey /
     *    navGiveUpAt / navLastPos / navLastMoveAt）。任何一处直接写 navTarget
     *    而漏掉计时器，新导航就会在第一次 tick 被判"卡了 6 秒"或撞上上次的
     *    5 秒冷静期，**静默失败**（人不动、日志还看不到放弃）。
     *
     *    实测：startGoto 修好后任务层 goto 正常了，但挖掘作业内部的
     *    "走到目标方块" 仍走不通 —— 因为它自己直接赋值 navTarget，
     *    没享受到同样的修复。
     */
    private static void setNavTarget(BlockPos target) {
        navTarget = target;
        navPath = java.util.Collections.emptyList();
        navIndex = 0;
        navNextPlanAt = 0;
        navStuck = false;
        navStuckJumps = 0;
        navRepaths = 0;
        navNodeSince = System.currentTimeMillis();
        navNodeKey = 0;
        navGiveUpAt = 0;
        navLastPos = Long.MIN_VALUE;
        navLastMoveAt = System.currentTimeMillis();
    }

    private static void startGoto(LocalPlayer p, BlockPos target, JsonObject out) {
        setNavTarget(target);
        out.addProperty("engine", "astar");
        out.addProperty("target", target.getX() + "," + target.getY() + "," + target.getZ());
    }

    private static void stopDigJob() {
        mineWants = null;
        mineTargetPos = null;
        mineBlacklist.clear();
        navDigPos = null;
    }

    private static void stopNav() {
        navTarget = null;
        navPath = java.util.Collections.emptyList();
        navIndex = 0;
        navStuck = false;
        followTarget = null;
    }

    /**
     * 每 tick 推进 A* 寻路。
     *
     * 滚动重规划：每 4 秒重新规划一次（世界会变，长路径必过期），
     * 中间只朝"下一个节点"按方向键走。
     */
    /**
     * 在 target 格放一个方块。
     *
     * 做法和真人一样：找一个相邻的实心方块，对着它的面右键。
     * 手上没指定方块时，自动找快捷栏里第一个"看起来是方块"的物品。
     */
    /**
     * 查一个物品的合成配方，返回 { result, count, grid:2|3, ingredients: [[候选id...], ...] }。
     * 优先返回 2x2 能做的（背包里就能合）；都不行就返回 3x3 的（需要工作台）。
     */
    private static boolean p_hasItem(Minecraft mc, net.minecraft.world.item.Item item) {
        var p = mc.player;
        if (p == null) return false;
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).getItem() == item) return true;
        }
        return false;
    }
    private static com.google.gson.JsonObject findRecipe(Minecraft mc, String want) {
        if (mc.level == null || want == null || want.isEmpty()) return null;
        String id = want.replace("minecraft:", "");
        net.minecraft.world.item.Item target;
        try {
            target = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .get(net.minecraft.resources.ResourceLocation.parse(id));
        } catch (Throwable t) {
            return null;
        }
        if (target == null || target == net.minecraft.world.item.Items.AIR) return null;

        com.google.gson.JsonObject fallback = null;
        for (var h : mc.level.getRecipeManager()
                .getAllRecipesFor(net.minecraft.world.item.crafting.RecipeType.CRAFTING)) {
            var recipe = h.value();
            net.minecraft.world.item.ItemStack result;
            try {
                result = recipe.getResultItem(mc.level.registryAccess());
            } catch (Throwable t) {
                continue;
            }
            if (result.getItem() != target) continue;

            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            o.addProperty("result", net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(result.getItem()).toString().replace("minecraft:", ""));
            o.addProperty("count", result.getCount());
            boolean small = recipe.canCraftInDimensions(2, 2);
            o.addProperty("grid", small ? 2 : 3);
            com.google.gson.JsonArray ings = new com.google.gson.JsonArray();
            for (var ing : recipe.getIngredients()) {
                if (ing == null || ing.isEmpty()) continue;
                com.google.gson.JsonArray opts = new com.google.gson.JsonArray();
                for (var st : ing.getItems()) {
                    if (st.isEmpty()) continue;
                    opts.add(net.minecraft.core.registries.BuiltInRegistries.ITEM
                            .getKey(st.getItem()).toString().replace("minecraft:", ""));
                }
                if (opts.size() > 0) ings.add(opts);
            }
            o.add("ingredients", ings);

            // 🔴 同一个产物有多个配方时必须挑，不能拿第一个。
            //    实测：stick 的 bamboo 版排在前面，她没有竹子也没有竹子来源，
            //    插件一路递归去合 bamboo，木镐永远做不出来
            //    （错误：craft(bamboo) 报成功但背包没有 bamboo 增加）。
            boolean hasBambooIngredient = false;
            int heldCount = 0;
            for (com.google.gson.JsonElement ie : ings) {
                com.google.gson.JsonArray arr = ie.getAsJsonArray();
                boolean anyHeld = false;
                for (com.google.gson.JsonElement oe : arr) {
                    String iid = oe.getAsString();
                    // 只认 bamboo 这个物品本身；bamboo_planks 是正经木板，不能误杀
                    if (iid.equals("bamboo")) hasBambooIngredient = true;
                    if (p_hasItemByName(mc, iid)) anyHeld = true;
                }
                if (anyHeld) heldCount++;
            }
            // 有竹子材料但身上没竹子 → 这个配方现在做不了，降权
            if (hasBambooIngredient && !p_hasItemByName(mc, "bamboo")) {
                if (fallback == null) fallback = o;
                continue;
            }
            // 材料齐得更多的优先；其次 2x2 优先
            if (small || heldCount > 0) return o;
            if (fallback == null) fallback = o;
        }
        return fallback;
    }

    /** 按物品 id（不带 minecraft:）判断玩家背包里有没有 */
    private static boolean p_hasItemByName(Minecraft mc, String id) {
        var p = mc.player;
        if (p == null) return false;
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            var st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String cur = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(st.getItem()).toString().replace("minecraft:", "");
            if (cur.equals(id)) return true;
        }
        return false;
    }

    private static boolean placeBlock(Minecraft mc, LocalPlayer p, BlockPos target, String want) {
        if (mc.gameMode == null || mc.level == null) return false;
        if (!mc.level.getBlockState(target).isAir()
                && !mc.level.getBlockState(target).canBeReplaced()) return false;

        // 选物品：指定了就找它，没指定就找快捷栏里能放的方块
        var inv = p.getInventory();
        int slot = -1;
        // 🔴 先找快捷栏；找不到就去主背包找，找到后**换到快捷栏**。
        //    原来只看 slot 0-8，而熔炉这类刚合成的东西都躺在主背包里 ——
        //    表现就是"手上有熔炉"却报"放不了：手上没有可放的方块"。
        int srcSlot = -1;
        for (int i = 0; i < 9; i++) {
            var st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(st.getItem()).toString().replace("minecraft:", "");
            boolean isBlockItem = st.getItem() instanceof net.minecraft.world.item.BlockItem;
            if (!isBlockItem) continue;
            if (want.isEmpty() || id.equals(want) || id.endsWith(":" + want)) {
                slot = i;
                break;
            }
            if (slot < 0) slot = i; // 兜底：任何一个方块物品
        }
        if (slot < 0) {
            // 主背包里找（InventoryMenu 的槽位 9..44 对应背包 0..35）
            for (int i = 9; i < inv.getContainerSize(); i++) {
                var st = inv.getItem(i);
                if (st.isEmpty()) continue;
                String id = net.minecraft.core.registries.BuiltInRegistries.ITEM
                        .getKey(st.getItem()).toString().replace("minecraft:", "");
                boolean isBlockItem = st.getItem() instanceof net.minecraft.world.item.BlockItem;
                if (!isBlockItem) continue;
                if (want.isEmpty() || id.equals(want) || id.endsWith(":" + want)) {
                    srcSlot = i;
                    break;
                }
            }
            if (srcSlot < 0) return false;
            // 换到当前选中的快捷栏槽。客户端要走 gameMode 的鼠标点击包，
            // 服务器才会同步（直接改 inventory 会 desync）。
            // 玩家背包菜单里：槽位 9..35 = 主背包 index 9..35（同号），
            // 参数 mouseButton 对 SWAP 来说是目标快捷栏位（0..8）。
            try {
                mc.gameMode.handleInventoryMouseClick(
                        p.containerMenu.containerId, srcSlot, inv.selected,
                        net.minecraft.world.inventory.ClickType.SWAP, p);
            } catch (Throwable t) {
                Log.warn("换到快捷栏失败：" + t);
                return false;
            }
            slot = inv.selected;
        }
        if (slot < 0) return false;
        p.getInventory().selected = slot;

        // 找依附面：target 的六个邻居里找第一个实心的
        BlockPos[] neighbours = {
                target.below(), target.above(), target.north(), target.south(), target.east(), target.west(),
        };
        net.minecraft.core.Direction[] faces = {
                net.minecraft.core.Direction.UP, net.minecraft.core.Direction.DOWN,
                net.minecraft.core.Direction.SOUTH, net.minecraft.core.Direction.NORTH,
                net.minecraft.core.Direction.WEST, net.minecraft.core.Direction.EAST,
        };
        for (int i = 0; i < neighbours.length; i++) {
            var nb = mc.level.getBlockState(neighbours[i]);
            if (nb.isAir() || !nb.isSolidRender(mc.level, neighbours[i])) continue;
            // 先瞄准，再点
            Vec3 hit = Vec3.atCenterOf(neighbours[i]);
            Vec3 eye = p.getEyePosition();
            double dx = hit.x - eye.x, dy = hit.y - eye.y, dz = hit.z - eye.z;
            double flat = Math.sqrt(dx * dx + dz * dz);
            p.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
            p.setYHeadRot(p.getYRot());
            p.setXRot((float) -Math.toDegrees(Math.atan2(dy, flat)));
            var hitResult = new net.minecraft.world.phys.BlockHitResult(
                    hit, faces[i], neighbours[i], false);
            var r = mc.gameMode.useItemOn(p, net.minecraft.world.InteractionHand.MAIN_HAND, hitResult);
            p.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
            if (r.consumesAction()) return true;
        }
        return false;
    }
    /** 把「当前客户端世界」包成 AStar 要的只读体素视图 */
    private static AStar.Voxels voxOf(Minecraft mc) {
        return (x, y, z) -> {
            if (mc.level == null) return "air";
            BlockPos q = new BlockPos(x, y, z);
            var bs = mc.level.getBlockState(q);
            if (bs.isAir()) return "air";
            return net.minecraft.core.registries.BuiltInRegistries.BLOCK
                    .getKey(bs.getBlock()).toString().replace("minecraft:", "");
        };
    }
    /* ------------------------------------------- 无 Baritone 的挖掘（A* 走过去 + 挖）--- */

    /** 把 "log,stone" 这种规格展开成通配模式列表 */
    private static java.util.List<String> expandWants(String spec) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String raw : spec.replace("minecraft:", "").toLowerCase().split("[,\\s]+")) {
            if (raw.isEmpty()) continue;
            switch (raw) {
                case "log", "logs", "wood" -> out.add("*_log");
                case "stone" -> {
                    out.add("stone");
                    out.add("cobblestone");
                    out.add("deepslate");
                }
                case "dirt" -> {
                    out.add("dirt");
                    out.add("grass_block");
                }
                default -> out.add(raw);
            }
        }
        return out;
    }

    private static boolean matchesWanted(String blockId, java.util.List<String> wants) {
        if (wants == null) return false;
        for (String w : wants) {
            if (w.startsWith("*") && blockId.endsWith(w.substring(1))) return true;
            if (w.endsWith("*") && blockId.startsWith(w.substring(0, w.length() - 1))) return true;
            if (w.equals(blockId)) return true;
        }
        return false;
    }

    /** 数背包里符合 wants 的物品个数 */
    private static int countHeldMatching(LocalPlayer p, java.util.List<String> wants) {
        int n = 0;
        var inv = p.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            var st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(st.getItem()).toString().replace("minecraft:", "");
            // 方块 oak_log 挖下来就是 oak_log 物品；石头挖下来是 cobblestone
            if (matchesWanted(id, wants)) n += st.getCount();
        }
        return n;
    }

    private static void startDigJob(LocalPlayer p, String spec, int count, int radius, JsonObject out) {
        mineWants = expandWants(spec);
        mineWantCount = Math.max(1, count);
        mineHaveAtStart = countHeldMatching(p, mineWants);
        mineTargetPos = null;
        mineStallAt = 0;
        mineLastDist = 1e9;
        mineBlacklist.clear();
        mineRadius = Math.max(8, Math.min(40, radius > 0 ? radius : 24));
        mineGiveUpAt = System.currentTimeMillis() + 120_000L; // 2 分钟挖不到就放弃
        out.addProperty("engine", "astar-dig");
        out.addProperty("want", String.join(",", mineWants));
        out.addProperty("need", mineWantCount);
        out.addProperty("have", mineHaveAtStart);
    }

    /**
     * 挖掘作业推进：找最近的方块 → A* 走过去 → 挖掉 → 重复，直到数量够。
     */
/** 给插件看的挖掘作业状态（让 GATHER 别盲等 60 秒） */
    public static com.google.gson.JsonObject mineJobJson() {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("active", mineWants != null);
        o.addProperty("want", mineWants == null ? "" : String.join(",", mineWants));
        o.addProperty("need", mineWantCount);
        o.addProperty("have", mineHaveAtStart);
        return o;
    }

    /**
     * 按方块类型选中快捷栏里最合适的工具。
     *
     * 石头/矿 → 镐；原木 → 斧；土/沙 → 锹；都没有就保持当前。
     * 只认快捷栏 0-8（手上能立刻拿到的）。
     */
    private static void selectToolFor(LocalPlayer p, String blockId) {
        if (blockId == null || "air".equals(blockId)) return;
        String want;
        if (blockId.endsWith("_ore") || blockId.equals("stone") || blockId.equals("cobblestone")
                || blockId.equals("deepslate") || blockId.equals("andesite") || blockId.equals("diorite")
                || blockId.equals("granite") || blockId.equals("tuff") || blockId.equals("obsidian")) {
            want = "_pickaxe";
        } else if (blockId.endsWith("_log") || blockId.endsWith("_planks")) {
            want = "_axe";
        } else if (blockId.equals("dirt") || blockId.equals("grass_block") || blockId.equals("sand")
                || blockId.equals("gravel") || blockId.equals("clay")) {
            want = "_shovel";
        } else {
            return;
        }
        var inv = p.getInventory();
        // 先看当前手上是不是已经对了
        String cur = net.minecraft.core.registries.BuiltInRegistries.ITEM
                .getKey(inv.getItem(inv.selected).getItem()).toString().replace("minecraft:", "");
        if (cur.endsWith(want)) return;
        for (int i = 0; i < 9; i++) {
            var st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(st.getItem()).toString().replace("minecraft:", "");
            if (id.endsWith(want)) {
                inv.selected = i;
                Log.info("换工具：" + id + "（挖 " + blockId + "）");
                return;
            }
        }
        // 🔴 手上没有对的工具就**别挖**：空手挖石头不掉东西，白挖。
        Log.warn("没有合适的工具挖 " + blockId + "（缺 " + want + "），挖了也不掉东西");
    }
    /**
     * 自救：斜着挖台阶往上爬。
     *
     * 为什么不能只跳：她在 10 格深的竖井里，头顶是实心石头，跳一次毫无意义。
     * 所以按真人的做法：把「前方一格、上方两格」挖空，然后前进+跳，站高一格。
     *
     * 每 tick 推进一步：先挖通，再动；四个方向轮着试，某个方向挖不动就换。
     */
    private static void applySurface(Minecraft mc, LocalPlayer p, long now) {
        if (!surfaceActive) return;
        if (now > surfaceUntil) {
            Log.warn("自救超时，放弃");
            surfaceActive = false;
            releaseNavKeys(mc);
            return;
        }
        BlockPos base = p.blockPosition();
        // 已经在露天地面了？
        // 🔴 不能只看"头顶三格空气"—— 竖井里也满足这个条件，
        //    结果自救一启动就报"完成"，人卡在洞里出不来（实测）。
        //    还要看四周至少有一个方向能走，才叫真的出来了。
        boolean headClear = mc.level.getBlockState(base).isAir()
                && mc.level.getBlockState(base.above()).isAir()
                && mc.level.getBlockState(base.above(2)).isAir()
                && !mc.level.getBlockState(base.below()).isAir();
        boolean canWalkOut = false;
        for (net.minecraft.core.Direction dd : new net.minecraft.core.Direction[]{
                net.minecraft.core.Direction.NORTH, net.minecraft.core.Direction.SOUTH,
                net.minecraft.core.Direction.EAST, net.minecraft.core.Direction.WEST}) {
            BlockPos side = base.relative(dd);
            // 🔴 光"旁边是空气"不算能走出去 —— 旁边若是悬空/深坑，
            //    她一样走不了（实测：判定为"已在开阔处"，实际一步都动不了）。
            //    能走出去 = 旁边两格是空气 **且脚下有地板能站**。
            boolean sideClear = mc.level.getBlockState(side).isAir()
                    && mc.level.getBlockState(side.above()).isAir();
            boolean sideFloor = !mc.level.getBlockState(side.below()).isAir();
            if (sideClear && sideFloor) {
                canWalkOut = true;
                break;
            }
        }
        if (headClear && canWalkOut) {
            Log.info("自救完成：已在开阔处 " + base.getX() + "," + base.getY() + "," + base.getZ());
            surfaceActive = false;
            releaseNavKeys(mc);
            return;
        }
        int[][] DIRS = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};
        int[] d = DIRS[surfaceDir % DIRS.length];
        BlockPos step = base.offset(d[0], 1, d[1]);   // 往上斜一格的落脚点
        BlockPos stepHead = step.above();
        String a = idAtSafe(mc, step);
        String b = idAtSafe(mc, stepHead);
        boolean clear = "air".equals(a) && "air".equals(b);
        if (!clear) {
            // 挖通这两格（同一个方块累积进度，否则永远挖不穿）
            BlockPos dig = !"air".equals(a) ? step : stepHead;
            if (mc.gameMode != null) {
                if (dig.equals(surfaceDigA)) {
                    mc.gameMode.continueDestroyBlock(dig, net.minecraft.core.Direction.UP);
                } else {
                    surfaceDigA = dig;
                    mc.gameMode.startDestroyBlock(dig, net.minecraft.core.Direction.UP);
                }
            }
            releaseNavKeys(mc);
            // 挖太久换方向（比如这块挖不动）
            if (surfaceDigB == null) surfaceDigB = dig;
            else if (!surfaceDigB.equals(dig)) { surfaceDigB = dig; }
            return;
        }
        surfaceDigA = null;
        surfaceDigB = null;
        // 通了：朝这个方向前进 + 跳
        double tx = step.getX() + 0.5;
        double tz = step.getZ() + 0.5;
        double dx = tx - p.getX();
        double dz = tz - p.getZ();
        p.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
        p.setYHeadRot(p.getYRot());
        setKey(mc.options.keyUp, true);
        if (p.onGround()) {
            setKey(mc.options.keyJump, true);
            jumpPressUntil = now + 300;
        }
        // 每 3 秒换一个方向试试（防止一直撞同一面墙）
        if (now % 3000 < 60) surfaceDir++;
    }
    private static void applyDig(Minecraft mc, LocalPlayer p, long now) {
        if (mineWants == null) return;
        if (now > mineGiveUpAt) {
            Log.warn("挖掘作业超时放弃：" + String.join(",", mineWants));
            mineWants = null;
            mineTargetPos = null;
            return;
        }
        // 够了吗
        int have = countHeldMatching(p, mineWants);
        if (have - mineHaveAtStart >= mineWantCount) {
            Log.info("挖掘完成：" + String.join(",", mineWants) + " +" + (have - mineHaveAtStart));
            mineWants = null;
            mineTargetPos = null;
            return;
        }
        // 锁定目标已经碎了 → 进入"捡东西"阶段。
        // 🔴 之前挖碎就立刻找下一个目标，掉落物留在原地没人捡 ——
        //    她站在 3 格外挖，玩家拾取半径只有 ~1 格，于是背包永远不涨。
        if (mineTargetPos != null && mc.level.getBlockState(mineTargetPos).isAir()) {
            mineTargetPos = null;
            mineCollectUntil = now + 6000;
        }
        // 捡东西阶段：**直接朝最近的掉落物实体走**（不是朝刚挖碎那个坑走 ——
        // 那种位置不满足站立条件，A* 到不了，她会原地干站着）。
        if (now < mineCollectUntil) {
            BlockPos drop = nearestDropPos(mc, p, 10);
            if (drop != null) {
                                setNavTarget(drop);
                return;
            }
            mineCollectUntil = 0; // 附近没掉落了，回去继续挖
        }
        // 没有目标就找最近的
        if (mineTargetPos == null) {
            mineTargetPos = findNearestBlock(mc, p, mineWants, mineRadius);
            if (mineTargetPos == null) {
                Log.warn("附近没有可挖的：" + String.join(",", mineWants));
                mineWants = null;
                return;
            }
            BlockPos approach = findApproach(mc, mineTargetPos);
            if (approach == null) {
                mineBlacklist.add(mineTargetPos.asLong());
                mineTargetPos = null;
                return;
            }
            setNavTarget(approach);
            mineStallAt = now;
            mineLastDist = 1e9;
        }
        double dist = Math.sqrt(p.getEyePosition().distanceToSqr(Vec3.atCenterOf(mineTargetPos)));
        // 🔴 状态日志：之前挖掘作业会「静默卡死」——
        //    石头就在 2 格外，作业说在跑，人不动、不挖、也不报错。
        //    有了这条，每次卡住都能看出停在哪一个分支。
        if (now - digDebugAt > 2000) {
            digDebugAt = now;
            Log.info("挖[" + String.join(",", mineWants) + "] 目标="
                    + mineTargetPos.getX() + "," + mineTargetPos.getY() + "," + mineTargetPos.getZ()
                    + " 距=" + String.format("%.1f", dist)
                    + " nav=" + (navTarget == null ? "无" : navTarget.getX() + "," + navTarget.getY() + "," + navTarget.getZ())
                    + " me=" + p.blockPosition().getX() + "," + p.blockPosition().getY() + "," + p.blockPosition().getZ());
        }
        // 到不了就换目标
        if (dist > 3.0 && Math.abs(dist - mineLastDist) < 0.05) {
            if (now - mineStallAt > 6000) {
                Log.warn("挖不到这个方块，拉黑换一个：" + mineTargetPos.getX() + "," + mineTargetPos.getY() + "," + mineTargetPos.getZ());
                mineBlacklist.add(mineTargetPos.asLong());
                navTarget = null;
                navPath = java.util.Collections.emptyList();
                mineTargetPos = null;
                return;
            }
        } else {
            mineStallAt = now;
            mineLastDist = dist;
        }
        if (dist > 4.3) {
            // 还没到：导航到方块旁边的可站点（不是方块本身）
            if (navTarget == null) {
                BlockPos approach = findApproach(mc, mineTargetPos);
                if (approach == null) {
                    mineTargetPos = null;
                    return;
                }
                setNavTarget(approach);
            }
            return;
        }
        // 到了：停下、看准、挖
        // 🔴 必须先换对的工具。空手挖石头也会碎，但**不掉任何东西** ——
        //    实测：方块确实变成 air、实体数 0、背包永远不涨。
        //    这一行曾经因为脚本替换丢过一次，白查了两个小时。
        selectToolFor(p, idAtSafe(mc, mineTargetPos));
        navTarget = null;
        releaseNavKeys(mc);
        Vec3 c = Vec3.atCenterOf(mineTargetPos);
        Vec3 eye = p.getEyePosition();
        double dx = c.x - eye.x;
        double dy = c.y - eye.y;
        double dz = c.z - eye.z;
        double flat = Math.sqrt(dx * dx + dz * dz);
        p.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
        p.setYHeadRot(p.getYRot());
        p.setXRot((float) -Math.toDegrees(Math.atan2(dy, flat)));
        if (mc.gameMode == null) return;
        if (mineTargetPos.equals(navDigPos)) {
            mc.gameMode.continueDestroyBlock(mineTargetPos, net.minecraft.core.Direction.UP);
        } else {
            navDigPos = mineTargetPos;
            mc.gameMode.startDestroyBlock(mineTargetPos, net.minecraft.core.Direction.UP);
        }
        p.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
        mineStallAt = now; // 正在挖，不算卡住
    }

/**
     * 找"站到方块旁边"的位置。
     *
     * 🔴 不能直接把方块本身当导航目标：树上的原木是浮空的（目标脚下=air），
     *    A* 要求终点能站，于是永远找不到路。必须找它旁边能站的地方。
     */
    private static BlockPos findApproach(Minecraft mc, BlockPos block) {
        AStar.Voxels v = voxOf(mc);
        BlockPos direct = AStar.findFeet(v, block.getX(), block.getZ(), block.getY());
        if (direct != null && Math.abs(direct.getY() - block.getY()) <= 5) return direct;
        for (int r = 1; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.abs(dx) != r && Math.abs(dz) != r) continue; // 只要这一圈
                    BlockPos cand = AStar.findFeet(v, block.getX() + dx, block.getZ() + dz, block.getY());
                    if (cand == null) continue;
                    if (Math.abs(cand.getY() - block.getY()) > 5) continue;
                    return cand;
                }
            }
        }
        return null;
    }

    /** 在玩家周围找一个符合 wants 的方块（由近到远，跳过够不到的深处） */
    /** 找最近的掉落物（ItemEntity）位置，用来走过去捡 */
    private static BlockPos nearestDropPos(Minecraft mc, LocalPlayer p, double maxDist) {
        if (mc.level == null) return null;
        BlockPos best = null;
        double bestD = maxDist * maxDist;
        for (var e : mc.level.entitiesForRendering()) {
            if (!(e instanceof net.minecraft.world.entity.item.ItemEntity)) continue;
            double d = e.distanceToSqr(p);
            if (d < bestD) {
                bestD = d;
                best = e.blockPosition();
            }
        }
        return best;
    }
    /** 这个方块有没有"露出来"（至少一面挨着空气）——只挖得着看得见的 */
    private static boolean isExposed(Minecraft mc, BlockPos q) {
        for (BlockPos n : new BlockPos[]{q.above(), q.north(), q.south(), q.east(), q.west(), q.below()}) {
            if (mc.level.getBlockState(n).isAir()) return true;
        }
        return false;
    }
    private static BlockPos findNearestBlock(Minecraft mc, LocalPlayer p, java.util.List<String> wants, int r) {
        BlockPos base = p.blockPosition();
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dy = -8; dy <= 8; dy++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos q = base.offset(dx, dy, dz);
                    var bs = mc.level.getBlockState(q);
                    if (bs.isAir()) continue;
                    String id = net.minecraft.core.registries.BuiltInRegistries.BLOCK
                            .getKey(bs.getBlock()).toString().replace("minecraft:", "");
                    if (!matchesWanted(id, wants)) continue;
                    if (mineBlacklist.contains(q.asLong())) continue;
                    // 🔴 不挖比自己脚低的**普通**方块。垂直往下挖会把掉落物往下带，
                    //    她顺着竖井一直往下追，永远捡不到
                    //    （实测连挖 6 层，方块确实碎了，背包还是 0）。
                    //    但**矿石例外**：地表的矿经常就在脚下一两格，
                    //    一刀切成"不许挖脚下"会让她永远挖不到煤矿/铁矿
                    //    （实测：煤矿就在 1.73 格外、比她低 1 格 → "附近没有可挖的"）。
                    //    矿石只允许往下 2 格，且挖完她会走到掉落物旁边捡，不会追竖井。
                    if (q.getY() < base.getY()) {
                        boolean isOre = id.endsWith("_ore");
                        if (!isOre || base.getY() - q.getY() > 2) continue;
                    }
                    double d = base.distSqr(q);
                    if (d >= bestD) continue;
                    // 🔴 只认**真够得着**的：先有可站点，且站过去后 3D 触及距离 <= 4.0。
                    //    不然会选树冠上那些"看得见摸不着"的方块，然后无限拉黑死循环
                    //    （实测：站在 y=64 地面，够不到 y=70 的原木）。
                    BlockPos ap = findApproach(mc, q);
                    if (ap == null) continue;
                    double reach = Math.sqrt(
                            Vec3.atCenterOf(ap).add(0, 1.62, 0).distanceToSqr(Vec3.atCenterOf(q)));
                    if (reach > 4.0) continue;
                    bestD = d;
                    best = q;
                }
            }
        }
        return best;
    }
    private static void applyNav(Minecraft mc, LocalPlayer p, long now) {
        // follow 模式：把跟随目标变成导航目标
        if (followTarget != null) {
            var who = mc.level.players().stream()
                    .filter(pl -> pl != p && pl.getName().getString().equalsIgnoreCase(followTarget))
                    .findFirst();
            if (who.isEmpty()) {
                followTarget = null;
            } else {
                BlockPos tp = who.get().blockPosition();
                if (navTarget == null || navTarget.distSqr(tp) > 9) {
                    navTarget = tp;
                    navNextPlanAt = 0; // 立即重规划
                }
            }
        }
        if (navTarget == null) {
            releaseNavKeys(mc);
            return;
        }
        // 到了
        double dist = Math.sqrt(p.blockPosition().distSqr(navTarget));
        if (dist <= 1.6) {
            releaseNavKeys(mc);
            if (followTarget == null) {
                navTarget = null;
                Log.info("A* 到达目标");
            } else {
                navTarget = null; // follow 会重新设
            }
            return;
        }
        // 规划（超时或没路径）
        if (now < navGiveUpAt) { releaseNavKeys(mc); return; }
        if (now >= navNextPlanAt || navPath.isEmpty()) {
            navNextPlanAt = now + 4000;
            navPath = AStar.findPath(voxOf(mc), p.blockPosition(), navTarget, 64);
            navIndex = 0;
            if (navPath.isEmpty()) {
                if (!navStuck) {
                    navStuck = true;
                    Log.warn("A* 找不到路 → " + navTarget.getX() + "," + navTarget.getY() + "," + navTarget.getZ());
                    // 诊断：把周围 3x3x3 的真实方块打出来，看清到底被什么挡住
                    BlockPos b0 = p.blockPosition();
                    StringBuilder sb = new StringBuilder("诊断 @").append(b0.getX()).append(',').append(b0.getY()).append(',').append(b0.getZ()).append(" | ");
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            for (int dz = -1; dz <= 1; dz++) {
                                BlockPos q = b0.offset(dx, dy, dz);
                                var bs = mc.level.getBlockState(q);
                                String id = bs.isAir() ? "air"
                                        : net.minecraft.core.registries.BuiltInRegistries.BLOCK
                                                .getKey(bs.getBlock()).toString().replace("minecraft:", "");
                                sb.append('[').append(dx).append(dy).append(dz).append(']').append(id).append(' ');
                            }
                        }
                    }
                    Log.warn(sb.toString());
                    Log.warn("目标距离=" + String.format("%.1f", Math.sqrt(b0.distSqr(navTarget)))
                            + " 目标方块=" + idAtSafe(mc, navTarget) + " 目标脚下=" + idAtSafe(mc, navTarget.below()));
                }
                releaseNavKeys(mc);
                return;
            }
            navStuck = false;
        }
        // 取下几个节点里第一个还没到的
        while (navIndex < navPath.size() - 1) {
            BlockPos n = navPath.get(navIndex);
            double d = Math.hypot(n.getX() + 0.5 - p.getX(), n.getZ() + 0.5 - p.getZ());
            if (d < 0.8) navIndex++;
            else break;
        }
if (navIndex >= navPath.size()) return;
        BlockPos node = navPath.get(navIndex);

        // 同一节点卡太久 → 认输。
        // 这条比"位置有没有变"可靠：她在原地上下跳时位置一直在抖，
        // 位置判据会被骗过去，节点判据不会。
        long nodeKey = node.asLong();
        if (nodeKey != navNodeKey) {
            navNodeKey = nodeKey;
            navNodeSince = now;
        } else if (now - navNodeSince > 6000) {
            // 🔴 放弃后必须**真的停下来**，否则调用方会重新设 navTarget，
            //    下一 tick 又满足超时条件 —— 结果每秒刷 20 次日志、客户端空转。
            //    实测日志：连续十几行 "A* 放弃：在节点 -8,69,74 卡了 6 秒"。
            Log.warn("A* 放弃：在节点 " + node.getX() + "," + node.getY() + "," + node.getZ()
                    + " 卡了 6 秒（我在 " + p.blockPosition().getX() + "," + p.blockPosition().getY()
                    + "," + p.blockPosition().getZ() + "）");
            stopNav();
            stopDigJob();          // 挖掘作业也一起停，否则它会立刻把目标设回来
            releaseNavKeys(mc);
            navGiveUpAt = now + 5000; // 5 秒内不再规划
            return;
        }

        // 先把这个节点挖通，**通了才往前走**。
        //
        // 🔴 三个曾经踩过的坑：
        //   1. 连 node.below() 也挖 —— 那是她要站的地板，结果一边走一边把地挖穿；
        //   2. 不管挖没挖通都按前进键 —— 石头还没破就撞墙，原地卡死；
        //   3. 挖的时候还在跑"卡住检测" → 每 1.5 秒重规划一次 → 目标方块一变，
        //      挖掘进度立刻归零，永远挖不穿。所以**挖的时候不重规划**，
        //      并且同一个方块用 continueDestroyBlock 累积进度。
        String atFeet = idAtSafe(mc, node);
        String atHead = idAtSafe(mc, node.above());
        boolean clear = "air".equals(atFeet) && "air".equals(atHead);

        if (!clear) {
            if (mc.gameMode != null) {
                BlockPos dig = !"air".equals(atFeet) ? node : node.above();
                if (dig.equals(navDigPos)) {
                    mc.gameMode.continueDestroyBlock(dig, net.minecraft.core.Direction.UP);
                } else {
                    navDigPos = dig;
                    mc.gameMode.startDestroyBlock(dig, net.minecraft.core.Direction.UP);
                }
            }
            // 🔴 正在挖的时候**不能算卡住**：徒手挖石头要 7.5 秒，
            //    而节点超时只有 6 秒 —— 结果永远"放弃"在半路上
            //    （实测：A* 放弃：在节点 -91,58,42 卡了 6 秒）。
            navNodeSince = now;
            releaseNavKeys(mc);
            return; // 没通：不重规划、不撞墙
        }
        navDigPos = null;

        // 卡住检测：**只在路已通的情况下**才算卡住（否则挖穿过程中会被误判）
// 🔴 只看**水平**位移。用 asLong() 会把"原地上下跳"也算成在动，
        //    结果她永远停在 70/71 之间弹，卡住检测和放弃逻辑都不触发。
        BlockPos bpNow = p.blockPosition();
        long nowPos = ((long) bpNow.getX() << 32) ^ (bpNow.getZ() & 0xffffffffL);
        if (nowPos != navLastPos) {
            navLastPos = nowPos;
            navLastMoveAt = now;
        } else if (now - navLastMoveAt > 1200) {
            // 路是通的却没动。按"人"的顺序试：
            //   1. 跳一下（1 格台阶）
            //   2. 连跳两次不行 → 重规划
            //   3. 重规划 4 次还不行 → 认输，别原地永远上下弹
            navLastMoveAt = now;
            setKey(mc.options.keyJump, true);
            jumpPressUntil = now + 350;
navStuckJumps++;
            // 卡住时把身前（朝向节点那一侧）的方块挖掉 —— 人被树叶/墙卡住也这么干
            if (mc.gameMode != null && navTarget != null) {
                BlockPos me2 = p.blockPosition();
                int sdx = Integer.compare(navTarget.getX(), me2.getX());
                int sdz = Integer.compare(navTarget.getZ(), me2.getZ());
                for (int dy = 0; dy <= 1; dy++) {
                    BlockPos front = me2.offset(sdx, dy, sdz);
                    if (mc.level.getBlockState(front).isAir()) continue;
                    mc.gameMode.startDestroyBlock(front, net.minecraft.core.Direction.UP);
                }
            }
            if (navStuckJumps % 2 == 0) {
                navNextPlanAt = 0;
                navRepaths++;
                Log.info("A* 卡住（跳了 " + navStuckJumps + " 次）→ 重规划 " + navRepaths);
            }
            if (navRepaths >= 4) {
                Log.warn("A* 放弃：上不去，目标 " + navTarget.getX() + "," + navTarget.getY() + "," + navTarget.getZ());
                stopNav();
                releaseNavKeys(mc);
                return;
            }
        } else {
            navStuckJumps = 0;
        }

        double dx = node.getX() + 0.5 - p.getX();
        double dz = node.getZ() + 0.5 - p.getZ();
        // 头朝行进方向（用户点名要求过）
        p.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
        p.setYHeadRot(p.getYRot());

if (navDebugAt == 0 || now - navDebugAt > 1000) {
            navDebugAt = now;
            Log.info("A* nav: node=" + node.getX() + "," + node.getY() + "," + node.getZ()
                    + " idx=" + navIndex + "/" + navPath.size()
                    + " me=" + p.blockPosition().getX() + "," + p.blockPosition().getY() + "," + p.blockPosition().getZ());
        }
        // 🔴 要往上跳之前，先确认**头顶第 3 格是空的**。
        //    在 2 格高的隧道里，头顶是石头 → 跳起来会撞头，永远上不去
        //    （实测：A* 放弃：在节点 -91,60,44 卡了 6 秒，我在 -91,59,43）。
        boolean needUp = node.getY() > p.getY() + 0.4;
        if (needUp) {
            BlockPos ceiling = p.blockPosition().above(2);
            if (!mc.level.getBlockState(ceiling).isAir()) {
                if (mc.gameMode != null) {
                    if (ceiling.equals(navDigPos)) {
                        mc.gameMode.continueDestroyBlock(ceiling, net.minecraft.core.Direction.UP);
                    } else {
                        navDigPos = ceiling;
                        mc.gameMode.startDestroyBlock(ceiling, net.minecraft.core.Direction.UP);
                    }
                }
                releaseNavKeys(mc);
                navNodeSince = now;   // 正在挖，不算卡住
                return;
            }
        }
        setKey(mc.options.keyUp, true);
        setKey(mc.options.keySprint, Math.hypot(dx, dz) > 6);
        if (needUp && p.onGround()) {
            setKey(mc.options.keyJump, true);
            jumpPressUntil = now + 250;
        }
    }

private static String idAtSafe(Minecraft mc, BlockPos pos) {
        if (mc.level == null) return "?";
        var bs = mc.level.getBlockState(pos);
        if (bs.isAir()) return "air";
        return net.minecraft.core.registries.BuiltInRegistries.BLOCK
                .getKey(bs.getBlock()).toString().replace("minecraft:", "");
    }

    private static java.util.List<BlockPos> softBlocksAt(Minecraft mc, BlockPos feet) {
        java.util.List<BlockPos> out = new java.util.ArrayList<>(2);
        for (BlockPos b : new BlockPos[]{feet, feet.above()}) {
            var bs = mc.level.getBlockState(b);
            if (bs.isAir()) continue;
            String id = net.minecraft.core.registries.BuiltInRegistries.BLOCK
                    .getKey(bs.getBlock()).toString().replace("minecraft:", "");
            if (id.endsWith("_leaves") || id.equals("short_grass") || id.equals("tall_grass")
                    || id.equals("fern") || id.endsWith("_sapling") || id.equals("vine")) {
                out.add(b);
            }
        }
        return out;
    }

    private static void releaseNavKeys(Minecraft mc) {
        setKey(mc.options.keyUp, false);
        setKey(mc.options.keySprint, false);
    }
    private static boolean baritoneChat(LocalPlayer p, String command, JsonObject out) {
        if (!hasBaritone()) {
            out.addProperty("ok", false);
            out.addProperty("error", "Baritone 未安装（modId=baritoe）");
            return false;
        }
        try {
            p.connection.sendChat("#" + command);
            out.addProperty("engine", "baritone-chat");
            out.addProperty("sent", "#" + command);
            return true;
        } catch (Throwable t) {
            out.addProperty("ok", false);
            out.addProperty("error", String.valueOf(t));
            return false;
        }
    }

    /**
     * 空闲时清掉寻路状态。
     *
     * 🔴 为什么需要：Baritone 做完任务后仍然保持 pathing 状态，
     *    会持续做路径计算和（如果开了）渲染，时间一长游戏就卡。
     *    这里检测"位置 3 秒没变 且 近期没有挖掘指令" → 发一次 #stop。
     */
    private static void idleStopChecker(Minecraft mc, LocalPlayer p, long now) {
        BlockPos pos = p.blockPosition();
        long hash = pos.asLong();
        if (hash != lastPosHash) {
            lastPosHash = hash;
            lastMoveAt = now;
            return;
        }
        if (lastMoveAt == 0) {
            lastMoveAt = now;
            return;
        }
        boolean still = now - lastMoveAt > 3000;
        boolean miningRecently = now - lastMineAt < 5000;
        boolean settingsDone = settingsIndex >= HUMAN_SETTINGS.length;
        if (still && !miningRecently && settingsDone && now - lastIdleStopAt > 20000) {
            lastIdleStopAt = now;
            JsonObject dummy = new JsonObject();
            baritoneChat(p, "stop", dummy);
            Log.info("空闲 3 秒 → 清掉 Baritone 寻路状态");
        }
    }
    /**
     * 远程服务器合成：走原版配方书的"摆料包"，再隔几 tick 点结果格。
     *
     * 为什么不能像单人世界那样直接改背包：远程服的服务端不归我们管，
     * 只能通过真实的物品栏交互来合成 —— 这也是"像真人"的做法。
     */
    private static void applyRecipeBookCraft(Minecraft mc, LocalPlayer p, long now) {
        if (rbRecipe == null || rbStage == 0) return;
        if (now > rbAt + 8000) {
            Log.warn("配方书合成超时: " + rbItem);
            rbRecipe = null;
            rbItem = null;
            rbStage = 0;
            return;
        }
        if (now < rbAt) return;
        if (rbStage == 1) {
            // 材料已摆好 → 点结果格，QUICK_MOVE 一次把能做的都取出来
            try {
                int cid = p.containerMenu.containerId;
                for (int i = 0; i < rbCount; i++) {
                    mc.gameMode.handleInventoryMouseClick(cid, 0, 0,
                            net.minecraft.world.inventory.ClickType.QUICK_MOVE, p);
                }
                rbStage = 2;
                rbAt = now + 250;
            } catch (Throwable t) {
                Log.error("点结果格失败", t);
                rbRecipe = null;
                rbItem = null;
                rbStage = 0;
            }
        } else if (rbStage == 2) {
            rbRecipe = null;
            rbItem = null;
            rbStage = 0;
        }
    }
    /**
     * 自卫反射：附近的怪贴脸就打回去。
     *
     * 为什么放在 mod 里而不是决策机里：被打是**反射级**事件，
     * 不该等决策机（可能根本没开）。这里只做最低限度：
     * 血够 → 打；血不够 → 不还手（逃跑交给上层）。
     *
     * 只在 bot 客户端生效（KEEP_RUNNING 由我们的启动器加），不干扰用户自己的客户端。
     */
    private static void selfDefense(Minecraft mc, LocalPlayer p, long now) {
        if (!KEEP_RUNNING) return;
        if (now < nextAttackAt) return;
        if (p.getHealth() < 8) return;
        if (mc.gameMode == null || mc.level == null) return;

        net.minecraft.world.entity.Entity best = null;
        double bestD = Double.MAX_VALUE;
        for (net.minecraft.world.entity.Entity e : mc.level.entitiesForRendering()) {
            if (!(e instanceof Monster)) continue;
            if (!e.isAlive()) continue;
            double d = e.distanceToSqr(p);
            if (d < bestD && d <= 16) {
                bestD = d;
                best = e;
            }
        }
        if (best == null) return;
        double dd = Math.sqrt(bestD);
        // 只有贴脸才打；远的交给 Baritone 或上层决策
        if (dd > 4.2) return;

        Vec3 target = best.getEyePosition();
        Vec3 eye = p.getEyePosition();
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double flat = Math.sqrt(dx * dx + dz * dz);
        p.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
        p.setYHeadRot(p.getYRot());
        p.setXRot((float) -Math.toDegrees(Math.atan2(dy, flat)));
        mc.gameMode.attack(p, best);
        p.swing(InteractionHand.MAIN_HAND);
        nextAttackAt = now + 650; // 大约剑的冷却速度
    }
    /* ------------------------------------------------------------------ 分发 --- */

    public static JsonObject execute(JsonObject cmd) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        JsonObject out = new JsonObject();
        if (p == null || mc.level == null) {
            out.addProperty("ok", false);
            out.addProperty("error", "玩家不在世界里");
            return out;
        }
        return execute(mc, p, cmd);
    }

    public static JsonObject execute(Minecraft mc, LocalPlayer p, JsonObject cmd) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        String action = cmd.has("action") ? cmd.get("action").getAsString() : "";

        try {
            switch (action) {
                case "ping" -> out.addProperty("pong", true);

                case "stop" -> {
                    // 先无条件停自己（A* / 挖掘作业 / 按键），Baritone 装了再让它停
                    stopNav();
                    stopDigJob();
                    releaseAll(mc);
                    if (hasBaritone()) baritoneChat(p, "stop", out);
                    out.addProperty("stopped", true);
                }

                case "say" -> {
                    String text = cmd.has("text") ? cmd.get("text").getAsString() : "";
                    if (!text.isEmpty()) p.connection.sendChat(text);
                }

                /**
                 * 执行一条真正的游戏指令（`/xxx`）。
                 *
                 * 为什么不复用 say：以 `/` 开头的消息走的是**指令封包**，不是聊天封包。
                 * 用 sendChat 发 "/dshmc spawn" 会被服务器当成一句普通聊天。
                 *
                 * 用途：给我一个入口去触发需要指令才能做的事（如生成假玩家），
                 * 也方便以后调试时敲任意指令。
                 */
                case "cmd" -> {
                    String text = cmd.has("text") ? cmd.get("text").getAsString() : "";
                    if (!text.isEmpty()) {
                        String t = text.startsWith("/") ? text.substring(1) : text;
                        p.connection.sendCommand(t);
                        out.addProperty("sent", t);
                    }
                }

                /**
                 * 打开 DS HMC 配置界面。
                 *
                 * 为什么不发 `/dshmcgui`：客户端指令是**客户端本地分发**的，
                 * 我们用 `sendCommand` 发出去会到服务端，服务端不认识这个指令。
                 * 所以这里直接调 setScreen。
                 */
                case "openGui" -> {
                    mc.execute(() -> mc.setScreen(new com.dshmc.config.ConfigScreen(mc.screen)));
                    out.addProperty("opened", true);
                }

                case "look" -> {
                    if (cmd.has("yaw")) p.setYRot(cmd.get("yaw").getAsFloat());
                    if (cmd.has("pitch")) p.setXRot(cmd.get("pitch").getAsFloat());
                    p.setYHeadRot(p.getYRot());
                    out.addProperty("yaw", p.getYRot());
                    out.addProperty("pitch", p.getXRot());
                }

                case "jump" -> {
                    long nowMs = System.currentTimeMillis();
                    if (nowMs >= nextJumpAllowed) {
                        setKey(mc.options.keyJump, true);
                        jumpPressUntil = nowMs + 120;
                        nextJumpAllowed = nowMs + 300;
                        wantJump = true;
                    }
                    out.addProperty("ok", true);
                }

                // ── 移动：交给 Baritone ──
                case "walk" -> {
                    int tx = cmd.has("x") ? (int) Math.floor(cmd.get("x").getAsDouble()) : p.blockPosition().getX();
                    int tz = cmd.has("z") ? (int) Math.floor(cmd.get("z").getAsDouble()) : p.blockPosition().getZ();
                    // Baritone 的 goto 只要 x z 就会在同一柱子上找落点；给了 y 更准
                    String arg = cmd.has("y")
                            ? tx + " " + cmd.get("y").getAsInt() + " " + tz
                            : tx + " " + tz;
                    baritoneChat(p, "goto " + arg, out);
                    out.addProperty("target", arg);
                }

                // ── 挖方块：Baritone 的 mine（数量 = 已有 + 想挖）──
                case "digNearest", "mine" -> {
                    String want = cmd.has("block") ? cmd.get("block").getAsString() : "log";
                    int count = cmd.has("count") ? cmd.get("count").getAsInt() : 0;
                    if (hasBaritone()) {
                        baritoneMine(p, want, count, out);
                    } else {
                        startDigJob(p, want, count, cmd.has("radius") ? cmd.get("radius").getAsInt() : 24, out);
                    }
                }

                // ── 任务层 ──
                case "task" -> {
                    String kind = cmd.has("kind") ? cmd.get("kind").getAsString() : "";
                    switch (kind) {
                        case "goto" -> {
                            int tx = cmd.has("x") ? cmd.get("x").getAsInt() : p.blockPosition().getX();
                            int tz = cmd.has("z") ? cmd.get("z").getAsInt() : p.blockPosition().getZ();
                            int ty = cmd.has("y") ? cmd.get("y").getAsInt() : Integer.MIN_VALUE;
                            if (hasBaritone()) {
                                String arg = ty != Integer.MIN_VALUE ? tx + " " + ty + " " + tz : tx + " " + tz;
                                baritoneChat(p, "goto " + arg, out);
                            } else {
                                // 没有 Baritone → 用自写 A*
                                BlockPos tgt;
                                if (ty != Integer.MIN_VALUE) {
                                    tgt = new BlockPos(tx, ty, tz);
                                } else {
                                    // 🔴 别拿"她当前的 y"凑：目标点的地面高度和她脚下不一样，
                                    //    那格往往是实心的 → A* 认为终点不可站 → 永远空路径。
                                    tgt = AStar.findFeet(voxOf(mc), tx, tz, p.blockPosition().getY());
                                    if (tgt == null) {
                                        out.addProperty("ok", false);
                                        out.addProperty("error",
                                                "目标 " + tx + "," + tz + " 上下 12 格内没有能站的地方");
                                        break;
                                    }
                                }
                                startGoto(p, tgt, out);
                            }
                        }
                        case "mine" -> {
                            String block = cmd.has("block") ? cmd.get("block").getAsString() : "";
                            if (block.isEmpty()) {
                                out.addProperty("ok", false);
                                out.addProperty("error", "mine 需要 block");
                                break;
                            }
                            int count = cmd.has("count") ? cmd.get("count").getAsInt() : 0;
                            baritoneMine(p, block, count, out);
                        }
                        case "follow" -> {
                            String who = cmd.has("player") ? cmd.get("player").getAsString() : "";
                            if (who.isEmpty()) {
                                out.addProperty("ok", false);
                                out.addProperty("error", "follow 需要 player");
                                break;
                            }
                            if (hasBaritone()) { baritoneChat(p, "follow " + who, out); } else { followTarget = who; followUntil = 0; out.addProperty("engine", "astar"); out.addProperty("following", who); }
                        }
                        case "come" -> {
                            String who = cmd.has("player") ? cmd.get("player").getAsString() : "";
                            var target = mc.level.players().stream()
                                    .filter(pl -> pl != p && (who.isEmpty()
                                            || pl.getName().getString().equalsIgnoreCase(who)))
                                    .findFirst();
                            if (target.isEmpty()) {
                                out.addProperty("ok", false);
                                out.addProperty("error", "找不到玩家 " + who);
                                break;
                            }
                            BlockPos pos = target.get().blockPosition();
                            baritoneChat(p, "goto " + pos.getX() + " " + pos.getY() + " " + pos.getZ(), out);
                            out.addProperty("player", target.get().getName().getString());
                        }
case "explore" -> {
                            // Baritone 的探索：它会往没去过的区块走，用来找动物/地形
                            baritoneChat(p, "explore", out);
                        }
                        case "stop" -> {
                            // 🔴 先无条件停自己（A* / 按键），再让 Baritone 停。
                            //    以前顺序反了：没装 Baritone 时 baritoneChat 直接返回 false，
                            //    结果 stop 报错、她的 A* 还在跑、键还按着 —— 停不下来。
                            stopNav();
                            stopDigJob();
                            releaseAll(mc);
                            if (hasBaritone()) baritoneChat(p, "stop", out);
                            else out.addProperty("engine", "astar");
                            out.addProperty("stopped", true);
                        }
                        case "status" -> {
                            // Baritone 的状态我们在客户端拿不到（模块不可见），
                            // 用玩家的真实状态代替：在哪、在动没动、背包
                            out.addProperty("x", p.blockPosition().getX());
                            out.addProperty("y", p.blockPosition().getY());
                            out.addProperty("z", p.blockPosition().getZ());
                            out.addProperty("moving", p.getDeltaMovement().horizontalDistanceSqr() > 1.0E-4);
                        }
                        default -> {
                            out.addProperty("ok", false);
                            out.addProperty("error", "未知任务: " + kind
                                    + "（支持 goto/mine/follow/come/stop/status）");
                        }
                    }
                    out.addProperty("layer", "task");
                }

                // ── 捡掉落物：走到最近物品实体 ──
                case "pickup" -> {
                    double maxD = cmd.has("radius") ? cmd.get("radius").getAsDouble() : 12.0;
                    Entity best = null;
                    double bestD = Double.MAX_VALUE;
                    for (Entity e : mc.level.entitiesForRendering()) {
                        if (!(e instanceof ItemEntity)) continue;
                        double d = e.distanceToSqr(p);
                        if (d < bestD && d <= maxD * maxD) {
                            bestD = d;
                            best = e;
                        }
                    }
                    if (best == null) {
                        out.addProperty("ok", false);
                        out.addProperty("error", "附近没有掉落物");
                    } else {
                        BlockPos dp = best.blockPosition();
                        out.addProperty("dist", Math.round(Math.sqrt(bestD) * 100) / 100.0);
                        out.addProperty("at", dp.getX() + "," + dp.getY() + "," + dp.getZ());
                        if (Math.sqrt(bestD) > 1.4) baritoneChat(p, "goto " + dp.getX() + " " + dp.getZ(), out);
                        else out.addProperty("close", true);
                    }
                }

                case "blockAt" -> {
                    if (!cmd.has("x") || !cmd.has("y") || !cmd.has("z")) {
                        out.addProperty("ok", false);
                        out.addProperty("error", "需要 x/y/z");
                        break;
                    }
                    BlockPos bp = new BlockPos(
                            (int) Math.floor(cmd.get("x").getAsDouble()),
                            (int) Math.floor(cmd.get("y").getAsDouble()),
                            (int) Math.floor(cmd.get("z").getAsDouble()));
                    BlockState bst = mc.level.getBlockState(bp);
                    out.addProperty("x", bp.getX());
                    out.addProperty("y", bp.getY());
                    out.addProperty("z", bp.getZ());
                    out.addProperty("block", BuiltInRegistries.BLOCK.getKey(bst.getBlock()).toString());
                    out.addProperty("air", bst.isAir());
                    out.addProperty("yaw", Math.round(p.getYRot() * 10) / 10.0);
                    out.addProperty("pitch", Math.round(p.getXRot() * 10) / 10.0);
                }

                case "attack" -> out.addProperty("ok", attackNearest(mc, p, cmd));

                case "use" -> {
                    int x = cmd.get("x").getAsInt();
                    int y = cmd.get("y").getAsInt();
                    int z = cmd.get("z").getAsInt();
                    BlockPos pos = new BlockPos(x, y, z);
                    mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND,
                            new BlockHitResult(Vec3.atCenterOf(pos), net.minecraft.core.Direction.UP, pos, false));
                    p.swing(InteractionHand.MAIN_HAND);
                }

                case "lookAtPlayer" -> {
                    lookTargetPlayer = cmd.has("player") ? cmd.get("player").getAsString() : null;
                    if (lookTargetPlayer != null && lookTargetPlayer.isEmpty()) lookTargetPlayer = null;
                }

                case "useItem" -> {
                    String hand = cmd.has("hand") ? cmd.get("hand").getAsString() : "main";
                    InteractionHand h = "off".equals(hand) ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
                    mc.gameMode.useItem(p, h);
                    p.swing(h);
                }

                case "selectSlot" -> {
                    int slot = cmd.has("slot") ? cmd.get("slot").getAsInt() : 0;
                    if (slot < 0 || slot > 8) {
                        out.addProperty("ok", false);
                        out.addProperty("error", "slot 必须在 0~8");
                        break;
                    }
                    p.getInventory().selected = slot;
                    out.addProperty("slot", slot);
                }

                // ── 容器 / 物品栏原语（箱子 / 熔炉 / 工作台都靠这几个）──
                //    Baritone 不会开箱子、不会摆合成台 —— 这是它缺的那一块。
                // ── 查配方 ──
                // 插件不再用写死的"合成依赖表"猜材料，直接问这里要真实配方。
                // 之前写死 planks:8，她明明有 4 块木板够做木镐，却被判成不够。
                case "recipe" -> {
                    String want = cmd.has("item") ? cmd.get("item").getAsString() : "";
                    var ri = findRecipe(mc, want);
                    if (ri == null) {
                        out.addProperty("ok", false);
                        out.addProperty("error", "没有这个配方: " + want);
                    } else {
                        out.add("recipe", ri);
                    }
                }
                // ── 放置方块（3x3 合成要放工作台；爬台阶要垫方块）──
                case "place" -> {
                    int px = cmd.has("x") ? cmd.get("x").getAsInt() : p.blockPosition().getX();
                    int py = cmd.has("y") ? cmd.get("y").getAsInt() : p.blockPosition().getY();
                    int pz = cmd.has("z") ? cmd.get("z").getAsInt() : p.blockPosition().getZ();
                    String want = cmd.has("block") ? cmd.get("block").getAsString() : "";
                    if (placeBlock(mc, p, new BlockPos(px, py, pz), want)) {
                        out.addProperty("placed", true);
                        out.addProperty("at", px + "," + py + "," + pz);
                    } else {
                        out.addProperty("ok", false);
                        out.addProperty("error", "放不了：手上没有可放的方块，或周围没有依附面");
                    }
                }
                // ── 自救：挖台阶往上爬 ──
                // 🔴 以前的 SURFACE 只调了一次 jump —— 她在 10 格深的竖井里
                //    跳一下当然出不来，实测被困 10 分钟。
                //    真人做法：斜着挖台阶，一格一格往上。
                case "surface" -> {
                    surfaceActive = true;
                    surfaceDir = 0;
                    surfaceUntil = System.currentTimeMillis() + 60_000L;
                    surfaceDigA = null;
                    surfaceDigB = null;
                    stopNav();
                    out.addProperty("engine", "surface-stairs");
                    out.addProperty("started", true);
                }

                case "containerOpen" -> {
                    int x = cmd.get("x").getAsInt();
                    int y = cmd.get("y").getAsInt();
                    int z = cmd.get("z").getAsInt();
                    BlockPos pos = new BlockPos(x, y, z);
                    mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND,
                            new BlockHitResult(Vec3.atCenterOf(pos), net.minecraft.core.Direction.UP, pos, false));
                    out.addProperty("opened", true);
                    out.addProperty("at", x + "," + y + "," + z);
                }

                case "containerList" -> out.add("menu", StateProvider.menu());

                case "containerClick" -> {
                    int slot = cmd.has("slot") ? cmd.get("slot").getAsInt() : -1;
                    if (slot < 0) {
                        out.addProperty("ok", false);
                        out.addProperty("error", "需要 slot");
                        break;
                    }
                    int button = cmd.has("button") ? cmd.get("button").getAsInt() : 0;
                    int mode = cmd.has("mode") ? cmd.get("mode").getAsInt() : 0;
                    var ct = switch (mode) {
                        case 1 -> net.minecraft.world.inventory.ClickType.QUICK_MOVE;
                        case 2 -> net.minecraft.world.inventory.ClickType.SWAP;
                        case 3 -> net.minecraft.world.inventory.ClickType.CLONE;
                        case 4 -> net.minecraft.world.inventory.ClickType.THROW;
                        case 5 -> net.minecraft.world.inventory.ClickType.QUICK_CRAFT;
                        case 6 -> net.minecraft.world.inventory.ClickType.PICKUP_ALL;
                        default -> net.minecraft.world.inventory.ClickType.PICKUP;
                    };
                    mc.gameMode.handleInventoryMouseClick(p.containerMenu.containerId, slot, button, ct, p);
                    out.addProperty("clicked", slot);
                    out.addProperty("containerId", p.containerMenu.containerId);
                }

                case "containerClose" -> {
                    p.closeContainer();
                    out.addProperty("closed", true);
                }

                case "craft" -> craft(mc, p, cmd, out);

                default -> {
                    out.addProperty("ok", false);
                    out.addProperty("error", "未知动作: " + action);
                }
            }
        } catch (Throwable t) {
            out.addProperty("ok", false);
            out.addProperty("error", String.valueOf(t));
            Log.error("执行 " + action + " 失败", t);
        }
        return out;
    }

    /* ---------------------------------------------------------------- 合成 --- */

    private static void craft(Minecraft mc, LocalPlayer p, JsonObject cmd, JsonObject out) {
        String raw = cmd.has("item") ? cmd.get("item").getAsString() : "";
        if (raw.isEmpty()) {
            out.addProperty("ok", false);
            out.addProperty("error", "item 为空");
            return;
        }
        String full = raw.contains(":") ? raw : "minecraft:" + raw;
        int times = cmd.has("count") ? Math.max(1, Math.min(64, cmd.get("count").getAsInt())) : 1;

        var server = mc.getSingleplayerServer();
        if (server == null) {
            // 远程服务器：服务端不归我们管，只能走原版配方书
            craftViaRecipeBook(mc, p, full, times, out);
            return;
        }
        var sp = server.getPlayerList().getPlayer(p.getUUID());
        if (sp == null) {
            out.addProperty("ok", false);
            out.addProperty("error", "服务端找不到这个玩家");
            return;
        }
        final String itemId = full;
        final int n = times;
        server.execute(() -> {
            try {
                int done = ServerCraft.craft(server, sp, itemId, n);
                Log.info("服务端合成 " + itemId + " ×" + done);
            } catch (Throwable t) {
                Log.error("服务端合成失败", t);
            }
        });
        out.addProperty("mode", "server");
        out.addProperty("item", full);
        out.addProperty("count", times);
    }

    /** 远程服务器：用原版配方书的摆料包 + 点结果格来合成 */
    private static void craftViaRecipeBook(Minecraft mc, LocalPlayer p, String full, int times, JsonObject out) {
        net.minecraft.world.item.Item target;
        try {
            target = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .get(net.minecraft.resources.ResourceLocation.parse(full));
        } catch (Throwable t) {
            out.addProperty("ok", false);
            out.addProperty("error", "非法物品 id: " + full);
            return;
        }
        if (target == null || target == net.minecraft.world.item.Items.AIR) {
            out.addProperty("ok", false);
            out.addProperty("error", "未知物品: " + full);
            return;
        }
        net.minecraft.world.item.crafting.RecipeHolder<net.minecraft.world.item.crafting.CraftingRecipe> found = null;
        for (var h : mc.level.getRecipeManager()
                .getAllRecipesFor(net.minecraft.world.item.crafting.RecipeType.CRAFTING)) {
            try {
                if (h.value().getResultItem(mc.level.registryAccess()).getItem() == target) {
                    found = h;
                    break;
                }
            } catch (Throwable ignored) {
            }
        }
        if (found == null) {
            out.addProperty("ok", false);
            out.addProperty("error", "没有合成配方: " + full);
            return;
        }
        // 2x2 的配方在背包格就能做；3x3 必须**已经打开工作台**。
        boolean bigGrid = !(p.containerMenu instanceof net.minecraft.world.inventory.InventoryMenu);
        if (!found.value().canCraftInDimensions(2, 2) && !bigGrid) {
            out.addProperty("ok", false);
            out.addProperty("error", "这个配方需要工作台(3x3)：先用 place 把工作台放到地上，"
                    + "再用 containerOpen 打开它: " + full);
            return;
        }
        if (p.containerMenu.containerId != p.inventoryMenu.containerId) {
            out.addProperty("ok", false);
            out.addProperty("error", "有别的 GUI 开着，先关掉");
            return;
        }
        mc.gameMode.handlePlaceRecipe(p.containerMenu.containerId, found, true);
        rbRecipe = found;
        rbItem = full;
        rbStage = 1;
        rbAt = System.currentTimeMillis() + 350;
        rbCount = Math.max(1, Math.min(16, times));
        out.addProperty("mode", "recipebook");
        out.addProperty("item", full);
        out.addProperty("count", times);
    }
    /* ---------------------------------------------------------------- 攻击 --- */

    private static boolean attackNearest(Minecraft mc, LocalPlayer p, JsonObject cmd) {
        double radius = cmd.has("radius") ? cmd.get("radius").getAsDouble() : 6.0;
        Entity best = null;
        double bestD = Double.MAX_VALUE;
        for (Entity e : mc.level.entitiesForRendering()) {
            if (!(e instanceof LivingEntity) || e == p) continue;
            if (!(e instanceof Monster) && !(e instanceof net.minecraft.world.entity.animal.Animal)) continue;
            double d = e.distanceToSqr(p);
            if (d < bestD && d <= radius * radius) {
                bestD = d;
                best = e;
            }
        }
        if (best == null) return false;
        Vec3 t = best.getEyePosition();
        Vec3 eye = p.getEyePosition();
        double dx = t.x - eye.x;
        double dy = t.y - eye.y;
        double dz = t.z - eye.z;
        double flat = Math.sqrt(dx * dx + dz * dz);
        p.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
        p.setYHeadRot(p.getYRot());
        p.setXRot((float) -Math.toDegrees(Math.atan2(dy, flat)));
        mc.gameMode.attack(p, best);
        p.swing(InteractionHand.MAIN_HAND);
        return true;
    }
}
