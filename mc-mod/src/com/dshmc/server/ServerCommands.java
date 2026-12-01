package com.dshmc.server;

import com.dshmc.bridge.DshMcMod;
import com.dshmc.bridge.Log;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

/**
 * `/dshmc` 原生指令。
 *
 * 为什么用原生指令而不是聊天 `!xxx`：
 *   · 有 Tab 补全、有参数校验、出错有标准红字
 *   · 不污染聊天记录、不会被当成聊天发给别的玩家
 *   · 单人世界的 integrated server 和专用服都能用
 */
@EventBusSubscriber(modid = DshMcMod.MODID)
public final class ServerCommands {

    private ServerCommands() {}

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent e) {
        CommandDispatcher<CommandSourceStack> d = e.getDispatcher();
        d.register(Commands.literal("dshmc")
                // 🔴 不能只写 hasPermission(2)：
                //    单人世界默认不开作弊，玩家权限等级是 0，指令会直接看不见，
                //    报「未知或不完整的命令」—— 看起来像没注册，其实是被藏了。
                .requires(src -> src.getServer().isSingleplayer() || src.hasPermission(2))
                .then(Commands.literal("spawn")
                        .executes(ctx -> spawnHere(ctx.getSource(), "Sakura"))
                        .then(Commands.argument("name", StringArgumentType.word())
                                .executes(ctx -> spawnHere(ctx.getSource(),
                                        StringArgumentType.getString(ctx, "name")))))
                .then(Commands.literal("despawn")
                        .executes(ctx -> {
                            FakePlayer.despawn(ctx.getSource().getServer());
                            ctx.getSource().sendSuccess(() -> Component.literal("§a假玩家已移除"), false);
                            return 1;
                        }))
                .then(Commands.literal("who")
                        .executes(ctx -> {
                            FakePlayer p = FakePlayer.current();
                            if (p == null || p.isRemoved()) {
                                ctx.getSource().sendSuccess(() -> Component.literal("§7当前没有假玩家"), false);
                            } else {
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                        "§a" + p.getGameProfile().getName()
                                                + " §7@" + (int) p.getX() + "," + (int) p.getY() + "," + (int) p.getZ()
                                                + "  hp=" + p.getHealth()
                                                + "  剩余路点=" + ServerActions.remaining()), false);
                            }
                            return 1;
                        }))
                .then(Commands.literal("goto")
                        .then(Commands.argument("x", IntegerArgumentType.integer())
                                .then(Commands.argument("y", IntegerArgumentType.integer())
                                        .then(Commands.argument("z", IntegerArgumentType.integer())
                                                .executes(ctx -> {
                                                    FakePlayer p = requirePlayer(ctx.getSource());
                                                    if (p == null) return 0;
                                                    int x = IntegerArgumentType.getInteger(ctx, "x");
                                                    int y = IntegerArgumentType.getInteger(ctx, "y");
                                                    int z = IntegerArgumentType.getInteger(ctx, "z");
                                                    boolean ok = ServerActions.walkTo(p, x, y, z, 256);
                                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                                            ok ? "§a开始走向 " + x + "," + y + "," + z
                                                               : "§c找不到路"), false);
                                                    return ok ? 1 : 0;
                                                })))))
                .then(Commands.literal("ride")
                        .executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    com.dshmc.server.Riding.get().status()), false);
                            return 1;
                        })
                        .then(Commands.literal("status").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    com.dshmc.server.Riding.get().status()), false);
                            return 1;
                        }))
                        .then(Commands.literal("stop").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            com.dshmc.server.Riding.get().stop(p);
                            ctx.getSource().sendSuccess(() -> Component.literal("已下坐骑"), false);
                            return 1;
                        }))
                        .then(Commands.argument("kind", StringArgumentType.word())
                                .executes(ctx -> {
                                    FakePlayer p = requirePlayer(ctx.getSource());
                                    if (p == null) return 0;
                                    String kind = StringArgumentType.getString(ctx, "kind");
                                    boolean ok = com.dshmc.server.Riding.get().start(p, kind, 16);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            ok ? "开始骑乘：" + com.dshmc.server.Riding.get().status()
                                                    : "骑不了：" + com.dshmc.server.Riding.get().status()),
                                            false);
                                    return ok ? 1 : 0;
                                })))
                .then(Commands.literal("stats").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            String s = Stats.summary(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(s), false);
                            return 1;
                        }))
                        .then(Commands.literal("light").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = HomeLight.get().start(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "开始给家里点火把" : "点灯失败：" + HomeLight.get().status()), false);
                            return ok ? 1 : 0;
                        }))
                        .then(Commands.literal("mood").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "心情：" + com.dshmc.brain.Mood.describe()), false);
                            return 1;
                        }))
                        .then(Commands.literal("camp")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = BaseCamp.get().start(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "开始摆露天基地" : "基地开工失败：" + BaseCamp.get().status()), false);
                            return ok ? 1 : 0;
                        })
                        .then(Commands.literal("status").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    BaseCamp.get().status()), false);
                            return 1;
                        }))
                        .then(Commands.literal("stop").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            BaseCamp.get().stop(p);
                            ctx.getSource().sendSuccess(() -> Component.literal("基地收工"), false);
                            return 1;
                        })))
                        .then(Commands.literal("home")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            var h = com.dshmc.brain.MotiveStore.get().homeAnchor();
                            ctx.getSource().sendSuccess(() -> Component.literal(h == null
                                    ? "home：未设置"
                                    : "home：(" + h.x() + ", " + h.y() + ", " + h.z() + ")"), false);
                            return h == null ? 0 : 1;
                        })
                        .then(Commands.literal("set").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            com.dshmc.brain.MotiveStore.get().setHome(
                                    p.getBlockX(), p.getBlockY(), p.getBlockZ());
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "home 已设为 " + p.blockPosition().toShortString()), false);
                            return 1;
                        })))
                        .then(Commands.literal("policy")
                        .executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "策略：" + PolicyRuntime.get().status()), false);
                            return 1;
                        })
                        .then(Commands.literal("reload").executes(ctx -> {
                            boolean ok = PolicyRuntime.get().load(PolicyRuntime.defaultPath());
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "策略已重载" : "策略加载失败：" + PolicyRuntime.get().status()), false);
                            return ok ? 1 : 0;
                        }))
                        .then(Commands.literal("on").executes(ctx -> {
                            PolicyRuntime.get().setEnabled(true);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "策略：" + PolicyRuntime.get().status()), false);
                            return 1;
                        }))
                        .then(Commands.literal("off").executes(ctx -> {
                            PolicyRuntime.get().setEnabled(false);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "策略：" + PolicyRuntime.get().status()), false);
                            return 1;
                        })))
                        .then(Commands.literal("stock").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            BlockPos pos = ServerInteract.nearestContainer(p, 16);
                            if (pos == null) {
                                ctx.getSource().sendSuccess(() -> Component.literal("16 格内没有容器"), false);
                                return 0;
                            }
                            var summary = ServerInteract.stockSummary(p, pos);
                            StringBuilder sb = new StringBuilder("库存 @" + pos.toShortString() + "：");
                            int total = 0;
                            for (var entry : summary.entrySet()) {
                                sb.append(entry.getKey()).append("×").append(entry.getValue()).append(" ");
                                total += entry.getValue();
                            }
                            sb.append("（共 ").append(total).append(" 件）");
                            ctx.getSource().sendSuccess(() -> Component.literal(sb.toString()), false);
                            return summary.size();
                        }))
                        .then(Commands.literal("yard").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = YardBuilder.get().startAt(p, p.blockPosition());
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "开始围 5x5 院子（南面留门洞）" : "材料不够或已在围"), false);
                            return ok ? 1 : 0;
                        }))
                        .then(Commands.literal("tidy").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = Tidy.get().start(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "开始把多余的东西收进箱子" : "附近没有箱子"), false);
                            return ok ? 1 : 0;
                        }))
                        .then(Commands.literal("explore").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = com.dshmc.brain.BrainRunner.exploreUnknown(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "去没探索过的区块走走" : "附近没有合适的未探索方向"), false);
                            return ok ? 1 : 0;
                        }))
                        .then(Commands.literal("plan").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            long tod = p.level().getDayTime() % 24000L;
                            var phase = com.dshmc.brain.Schedule.phaseOf(tod);
                            var slot = com.dshmc.brain.Schedule.slotFor(phase);
                            var f = com.dshmc.brain.Snapshot.read(p, 0, java.util.Map.of());
                            String msg = "时段=" + phase + " dayTime=" + tod
                                    + " 建议=" + slot.preferredGoal() + "（" + slot.note() + "）"
                                    + " 权重示例=mine_iron×"
                                    + com.dshmc.brain.Schedule.weightMultiplier(phase, "mine_iron")
                                    + " 户外安全=" + com.dshmc.brain.Schedule.outdoorSafe(
                                            phase, f.isNight(), f.hostileDist());
                            ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
                            return 1;
                        }))
                        .then(Commands.literal("explored").executes(ctx -> {
                            var ex = com.dshmc.brain.Exploration.get();
                            String msg = "已探索区块=" + ex.visitedCount()
                                    + " 最近路标=" + ex.recentWaypoints(5);
                            ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
                            return 1;
                        }))
                        .then(Commands.literal("bridge").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = ServerActions.bridgeAhead(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "搭了一格桥" : "搭不了（没缺口/没材料）"), false);
                            return ok ? 1 : 0;
                        }))
                        .then(Commands.literal("probe")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p != null) com.dshmc.server.WallProbe.get().forceNext();
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    com.dshmc.server.WallProbe.get().status()), false);
                            return 1;
                        }))
                .then(Commands.literal("shelter")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = Shelter.get().start(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "开始围庇护所" : "围不了：" + Shelter.get().status()), false);
                            return ok ? 1 : 0;
                        })
                        .then(Commands.literal("status").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    Shelter.get().status()), false);
                            return 1;
                        }))
                        .then(Commands.literal("stop").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            Shelter.get().stop(p);
                            ctx.getSource().sendSuccess(() -> Component.literal("已停止"), false);
                            return 1;
                        })))
                .then(Commands.literal("mine")
                        .then(Commands.argument("block", StringArgumentType.word())
                                .executes(ctx -> {
                                    FakePlayer p = requirePlayer(ctx.getSource());
                                    if (p == null) return 0;
                                    String id = StringArgumentType.getString(ctx, "block")
                                            .replace("minecraft:", "");
                                    int r = 8;
                                    double reach = 4.5;
                                    // 先找伸手能碰到的 —— 玩家真实的挖法是"挖看得见的"
                                    BlockPos near = ServerActions.findNearestInReach(p, id, r, reach);
                                    if (near != null) {
                                        boolean ok = ServerActions.dig(p, near);
                                        ctx.getSource().sendSuccess(() -> Component.literal(
                                                ok ? "§a挖掉 " + near.toShortString() : "§c挖不动 " + near.toShortString()), false);
                                        return ok ? 1 : 0;
                                    }
                                    // 够不着：找最近的并走过去
                                    BlockPos far = ServerActions.findNearest(p, id, r);
                                    if (far == null) {
                                        ctx.getSource().sendSuccess(
                                                () -> Component.literal("§c" + r + " 格内没有 " + id), false);
                                        return 0;
                                    }
                                    double dist = Math.sqrt(far.distToCenterSqr(p.position()));
                                    boolean planned = ServerActions.walkTo(p, far.getX(), far.getY() + 1, far.getZ(), 256);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            planned
                                                    ? "§e够不着，先走向 " + far.toShortString() + "（" + (int) dist + " 格）"
                                                    : "§c找不到去 " + far.toShortString() + " 的路"), false);
                                    return planned ? 1 : 0;
                                })))
                .then(Commands.literal("attack")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            var target = ServerActions.findNearestEntity(p,
                                    net.minecraft.world.entity.monster.Monster.class, 8);
                            if (target == null) {
                                ctx.getSource().sendSuccess(() -> Component.literal("§7附近没有怪"), false);
                                return 0;
                            }
                            boolean ok = ServerActions.attack(p, target);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "§a攻击了 " + target.getName().getString() : "§c打不到"), false);
                            return ok ? 1 : 0;
                        }))
                .then(Commands.literal("stop")
                        .executes(ctx -> {
                            FakePlayer p = FakePlayer.current();
                            if (p != null) ServerActions.stop(p);
                            ctx.getSource().sendSuccess(() -> Component.literal("§a已停下"), false);
                            return 1;
                        }))
                // 交互工具：聊天/跟随/放置/容器/熔炉/合成/吃/状态/语料开关
                .then(Commands.literal("say")
                        .then(Commands.argument("text", StringArgumentType.greedyString())
                                .executes(ctx -> {
                                    FakePlayer p = requirePlayer(ctx.getSource());
                                    if (p == null) return 0;
                                    boolean ok = ServerInteract.say(p,
                                            StringArgumentType.getString(ctx, "text"));
                                    return ok ? 1 : 0;
                                })))
                .then(Commands.literal("follow")
                        .executes(ctx -> followCmd(ctx, null))
                        .then(Commands.argument("name", StringArgumentType.word())
                                .executes(ctx -> followCmd(ctx,
                                        StringArgumentType.getString(ctx, "name")))))
                .then(Commands.literal("come")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            ServerPlayer src = ctx.getSource().getPlayer();
                            if (src == null) {
                                ctx.getSource().sendFailure(Component.literal("需要真人玩家执行"));
                                return 0;
                            }
                            boolean ok = ServerActions.walkTo(p, src.getBlockX(), src.getBlockY(),
                                    src.getBlockZ(), 256, 30);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "§a走向 " + src.getGameProfile().getName() : "§c找不到路"), false);
                            return ok ? 1 : 0;
                        }))
                .then(Commands.literal("place")
                        .then(Commands.argument("block", StringArgumentType.word())
                                .executes(ctx -> {
                                    FakePlayer p = requirePlayer(ctx.getSource());
                                    if (p == null) return 0;
                                    String id = StringArgumentType.getString(ctx, "block")
                                            .replace("minecraft:", "");
                                    boolean ok = ServerInteract.placeFromInventory(p, id);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            ok ? "§a放置了 " + id : "§c放不上去（背包没有/位置不行）"), false);
                                    return ok ? 1 : 0;
                                })))
                .then(Commands.literal("craft")
                        .then(Commands.argument("item", StringArgumentType.word())
                                .executes(ctx -> craftCmd(ctx, 1))
                                .then(Commands.argument("count", IntegerArgumentType.integer(1))
                                        .executes(ctx -> craftCmd(ctx,
                                                IntegerArgumentType.getInteger(ctx, "count"))))))
                .then(Commands.literal("eat")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = com.dshmc.brain.BrainRunner.eatNow(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "§a吃了东西" : "§7背包里没有能吃的"), false);
                            return ok ? 1 : 0;
                        }))
                .then(Commands.literal("chest")
                        .then(Commands.literal("list").executes(ctx -> chestListCmd(ctx)))
                        .then(Commands.literal("take")
                                .then(Commands.argument("item", StringArgumentType.word())
                                        .executes(ctx -> chestCmd(ctx, "take", 1))
                                        .then(Commands.argument("count", IntegerArgumentType.integer(1))
                                                .executes(ctx -> chestCmd(ctx, "take",
                                                        IntegerArgumentType.getInteger(ctx, "count"))))))
                        .then(Commands.literal("put")
                                .then(Commands.argument("item", StringArgumentType.word())
                                        .executes(ctx -> chestCmd(ctx, "put", 1))
                                        .then(Commands.argument("count", IntegerArgumentType.integer(1))
                                                .executes(ctx -> chestCmd(ctx, "put",
                                                        IntegerArgumentType.getInteger(ctx, "count")))))))
                .then(Commands.literal("furnace")
                        .then(Commands.literal("status").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            String s = ServerInteract.furnaceStatus(p);
                            ctx.getSource().sendSuccess(() -> Component.literal("§e熔炉 " + s), false);
                            return 1;
                        }))
                        .then(Commands.literal("put")
                                .executes(ctx -> furnaceCmd(ctx, "put", null, 1))
                                .then(Commands.argument("item", StringArgumentType.word())
                                        .executes(ctx -> furnaceCmd(ctx, "put",
                                                StringArgumentType.getString(ctx, "item"), 1))
                                        .then(Commands.argument("count",
                                                        IntegerArgumentType.integer(1))
                                                .executes(ctx -> furnaceCmd(ctx, "put",
                                                        StringArgumentType.getString(ctx, "item"),
                                                        IntegerArgumentType.getInteger(ctx, "count"))))))
                        .then(Commands.literal("take")
                                .executes(ctx -> furnaceCmd(ctx, "take", null, 1))
                                .then(Commands.argument("item", StringArgumentType.word())
                                        .executes(ctx -> furnaceCmd(ctx, "take",
                                                StringArgumentType.getString(ctx, "item"), 1))))
                        .then(Commands.literal("smelt")
                                .then(Commands.argument("item", StringArgumentType.word())
                                        .executes(ctx -> furnaceSmeltCmd(ctx,
                                                StringArgumentType.getString(ctx, "item"), 1))
                                        .then(Commands.argument("count",
                                                        IntegerArgumentType.integer(1))
                                                .executes(ctx -> furnaceSmeltCmd(ctx,
                                                        StringArgumentType.getString(ctx, "item"),
                                                        IntegerArgumentType.getInteger(ctx, "count")))))))
                .then(Commands.literal("status")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            var last = com.dshmc.brain.BrainRunner.last();
                            var store = com.dshmc.brain.MotiveStore.get();
                            store.load();
                            String s = "§e" + p.getGameProfile().getName()
                                    + " §7@" + (int) p.getX() + "," + (int) p.getY()
                                    + "," + (int) p.getZ()
                                    + " hp=" + p.getHealth() + " food=" + p.getFoodData().getFoodLevel()
                                    + " goal=" + com.dshmc.brain.BrainRunner.currentGoal()
                                    + (last == null ? "" : " action=" + (last.action() == null ? "-" : last.action().type())
                                    + " basis=" + last.basis())
                                    + " §7| motive=" + store.count()
                                    + " | trace=" + (com.dshmc.bridge.Trace.enabled() ? "on" : "off")
                                    + " rows=" + com.dshmc.bridge.Trace.rowsWritten();
                            ctx.getSource().sendSuccess(() -> Component.literal(s), false);
                            return 1;
                        }))
                .then(Commands.literal("trace")
                        .then(Commands.literal("on").executes(ctx -> traceCmd(ctx, true)))
                        .then(Commands.literal("off").executes(ctx -> traceCmd(ctx, false)))
                        .then(Commands.literal("status").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "§etrace=" + (com.dshmc.bridge.Trace.enabled() ? "on" : "off")
                                            + " rows=" + com.dshmc.bridge.Trace.rowsWritten()
                                            + " dropped=" + com.dshmc.bridge.Trace.droppedRows()
                                            + " dir=" + com.dshmc.bridge.Trace.currentDir()), false);
                            return 1;
                        })))
                // 陪伴第三课：说话（供应商 + 双协议）
                .then(Commands.literal("talk")
                        .executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    com.dshmc.bridge.Say.get().status()), false);
                            return 1;
                        })
                        .then(Commands.literal("status").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    com.dshmc.bridge.Say.get().status()), false);
                            return 1;
                        }))
                        .then(Commands.literal("reload").executes(ctx -> {
                            com.dshmc.bridge.Say.get().reload();
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "已重读 llm.json：" + com.dshmc.bridge.Say.get().status()), false);
                            return 1;
                        }))
                        .then(Commands.literal("on").executes(ctx -> {
                            com.dshmc.bridge.Say.get().setEnabled(true);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "说话：开（运行时，不写文件）"), false);
                            return 1;
                        }))
                        .then(Commands.literal("off").executes(ctx -> {
                            com.dshmc.bridge.Say.get().setEnabled(false);
                            ctx.getSource().sendSuccess(() -> Component.literal("说话：关"), false);
                            return 1;
                        }))
                        .then(Commands.literal("reply")
                                .executes(ctx -> {
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "接话：" + (com.dshmc.bridge.Say.get().isReplyChat()
                                                    ? "开（被点名/问句才回）" : "关")), false);
                                    return 1;
                                })
                                .then(Commands.literal("on").executes(ctx -> {
                                    com.dshmc.bridge.Say.get().setReplyChat(true);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "接话：开"), false);
                                    return 1;
                                }))
                                .then(Commands.literal("off").executes(ctx -> {
                                    com.dshmc.bridge.Say.get().setReplyChat(false);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "接话：关"), false);
                                    return 1;
                                })))
                        .then(Commands.literal("providers").executes(ctx -> {
                            final CommandSourceStack src = ctx.getSource();
                            src.sendSuccess(() -> Component.literal(
                                    "§7正在探测各供应商的模型列表…"), false);
                            com.dshmc.bridge.Say.get().probeProviders(() -> {
                                try {
                                    final String table = com.dshmc.bridge.Say.get().providersTable();
                                    // 控制台/RCON 也能看到（玩家侧另有聊天消息）
                                    Log.info("[SAY] 供应商探测结果：\n" + table);
                                    src.getServer().execute(() -> src.sendSuccess(
                                            () -> Component.literal(table), false));
                                } catch (Throwable t) {
                                    Log.warn("[SAY] 供应商表构建失败：" + t);
                                }
                            });
                            return 1;
                        }))
                        .then(Commands.literal("provider")
                                .executes(ctx -> {
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            com.dshmc.bridge.Say.get().providersTable()), false);
                                    return 1;
                                })
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String id = StringArgumentType.getString(ctx, "id");
                                            boolean ok = com.dshmc.bridge.Say.get().setProvider(id);
                                            ctx.getSource().sendSuccess(() -> Component.literal(
                                                    ok ? "供应商已切到 " + id + "，模型："
                                                            + com.dshmc.bridge.Say.get().status()
                                                            : "没有这个供应商：" + id
                                                            + "（/dshmc talk providers 看列表）"), false);
                                            return ok ? 1 : 0;
                                        })))
                        .then(Commands.literal("models").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    com.dshmc.bridge.Say.get().modelsTable()), false);
                            return 1;
                        }))
                        .then(Commands.literal("model")
                                .then(Commands.argument("name", StringArgumentType.greedyString())
                                        .executes(ctx -> {
                                            String m = StringArgumentType.getString(ctx, "name");
                                            boolean ok = com.dshmc.bridge.Say.get().setModel(m);
                                            ctx.getSource().sendSuccess(() -> Component.literal(
                                                    ok ? "模型已切到 " + m : "模型名不能为空"), false);
                                            return ok ? 1 : 0;
                                        })))
                        .then(Commands.literal("test").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            String name = p.getGameProfile().getName();
                            ServerPlayer other = ServerInteract.nearestPlayer(p, 32);
                            if (other != null) name = other.getGameProfile().getName();
                            String line = com.dshmc.bridge.Say.get()
                                    .trySpeakNow(p, name, "现在（测试）");
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    line == null ? "（没有说出话，看 /dshmc talk status）"
                                            : "说了：" + line), false);
                            return line == null ? 0 : 1;
                        })))
                // 陪伴：最近玩家/上次见面
                .then(Commands.literal("player")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            ServerPlayer other = ServerInteract.nearestPlayer(p, 64);
                            String name = other == null ? "" : other.getGameProfile().getName();
                            var last = name.isBlank() ? null
                                    : com.dshmc.brain.Memory.get().lastPlayerSeen(name);
                            var share = name.isBlank() ? null
                                    : com.dshmc.brain.Memory.get().lastShared(name);
                            String msg = other == null
                                    ? "附近没有其他玩家（上次见：" + (last == null ? "无记录"
                                            : name + " " + (System.currentTimeMillis() - last.t()) / 1000 + "s 前") + "）"
                                    : name + " 在 " + (int) p.distanceTo(other) + " 格外"
                                            + (last == null ? "（第一次见）"
                                                    : "（上次见 "
                                                            + (System.currentTimeMillis() - last.t()) / 1000
                                                            + "s 前）");
                            if (share != null) {
                                msg += " ｜最近一起： " + share.what()
                                        + "（" + (System.currentTimeMillis() - share.t()) / 1000 + "s 前）";
                            }
                            msg += " ｜熟悉度：" + com.dshmc.bridge.Say.get().familiarity();
                            String out = msg;
                            ctx.getSource().sendSuccess(() -> Component.literal(out), false);
                            return 1;
                        }))
                // 方块交互 / 睡觉
                .then(Commands.literal("use")
                        .then(Commands.argument("x", IntegerArgumentType.integer())
                                .then(Commands.argument("y", IntegerArgumentType.integer())
                                        .then(Commands.argument("z", IntegerArgumentType.integer())
                                                .executes(ctx -> {
                                                    FakePlayer p = requirePlayer(ctx.getSource());
                                                    if (p == null) return 0;
                                                    BlockPos pos = new BlockPos(
                                                            IntegerArgumentType.getInteger(ctx, "x"),
                                                            IntegerArgumentType.getInteger(ctx, "y"),
                                                            IntegerArgumentType.getInteger(ctx, "z"));
                                                    boolean ok = ServerInteract.useBlock(p, pos,
                                                            net.minecraft.core.Direction.UP);
                                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                                            (ok ? "§a已交互 " : "§c交互失败/太远 ")
                                                                    + pos.toShortString()), false);
                                                    return ok ? 1 : 0;
                                                })))))
                .then(Commands.literal("ride")
                        .executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    com.dshmc.server.Riding.get().status()), false);
                            return 1;
                        })
                        .then(Commands.literal("status").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    com.dshmc.server.Riding.get().status()), false);
                            return 1;
                        }))
                        .then(Commands.literal("stop").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            com.dshmc.server.Riding.get().stop(p);
                            ctx.getSource().sendSuccess(() -> Component.literal("已下坐骑"), false);
                            return 1;
                        }))
                        .then(Commands.argument("kind", StringArgumentType.word())
                                .executes(ctx -> {
                                    FakePlayer p = requirePlayer(ctx.getSource());
                                    if (p == null) return 0;
                                    String kind = StringArgumentType.getString(ctx, "kind");
                                    boolean ok = com.dshmc.server.Riding.get().start(p, kind, 16);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            ok ? "开始骑乘：" + com.dshmc.server.Riding.get().status()
                                                    : "骑不了：" + com.dshmc.server.Riding.get().status()),
                                            false);
                                    return ok ? 1 : 0;
                                })))
                .then(Commands.literal("stats").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            String s = Stats.summary(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(s), false);
                            return 1;
                        }))
                        .then(Commands.literal("light").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = HomeLight.get().start(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "开始给家里点火把" : "点灯失败：" + HomeLight.get().status()), false);
                            return ok ? 1 : 0;
                        }))
                        .then(Commands.literal("mood").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "心情：" + com.dshmc.brain.Mood.describe()), false);
                            return 1;
                        }))
                        .then(Commands.literal("camp")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = BaseCamp.get().start(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "开始摆露天基地" : "基地开工失败：" + BaseCamp.get().status()), false);
                            return ok ? 1 : 0;
                        })
                        .then(Commands.literal("status").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    BaseCamp.get().status()), false);
                            return 1;
                        }))
                        .then(Commands.literal("stop").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            BaseCamp.get().stop(p);
                            ctx.getSource().sendSuccess(() -> Component.literal("基地收工"), false);
                            return 1;
                        })))
                        .then(Commands.literal("home")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            var h = com.dshmc.brain.MotiveStore.get().homeAnchor();
                            ctx.getSource().sendSuccess(() -> Component.literal(h == null
                                    ? "home：未设置"
                                    : "home：(" + h.x() + ", " + h.y() + ", " + h.z() + ")"), false);
                            return h == null ? 0 : 1;
                        })
                        .then(Commands.literal("set").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            com.dshmc.brain.MotiveStore.get().setHome(
                                    p.getBlockX(), p.getBlockY(), p.getBlockZ());
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "home 已设为 " + p.blockPosition().toShortString()), false);
                            return 1;
                        })))
                        .then(Commands.literal("policy")
                        .executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "策略：" + PolicyRuntime.get().status()), false);
                            return 1;
                        })
                        .then(Commands.literal("reload").executes(ctx -> {
                            boolean ok = PolicyRuntime.get().load(PolicyRuntime.defaultPath());
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "策略已重载" : "策略加载失败：" + PolicyRuntime.get().status()), false);
                            return ok ? 1 : 0;
                        }))
                        .then(Commands.literal("on").executes(ctx -> {
                            PolicyRuntime.get().setEnabled(true);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "策略：" + PolicyRuntime.get().status()), false);
                            return 1;
                        }))
                        .then(Commands.literal("off").executes(ctx -> {
                            PolicyRuntime.get().setEnabled(false);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "策略：" + PolicyRuntime.get().status()), false);
                            return 1;
                        })))
                        .then(Commands.literal("stock").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            BlockPos pos = ServerInteract.nearestContainer(p, 16);
                            if (pos == null) {
                                ctx.getSource().sendSuccess(() -> Component.literal("16 格内没有容器"), false);
                                return 0;
                            }
                            var summary = ServerInteract.stockSummary(p, pos);
                            StringBuilder sb = new StringBuilder("库存 @" + pos.toShortString() + "：");
                            int total = 0;
                            for (var entry : summary.entrySet()) {
                                sb.append(entry.getKey()).append("×").append(entry.getValue()).append(" ");
                                total += entry.getValue();
                            }
                            sb.append("（共 ").append(total).append(" 件）");
                            ctx.getSource().sendSuccess(() -> Component.literal(sb.toString()), false);
                            return summary.size();
                        }))
                        .then(Commands.literal("yard").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = YardBuilder.get().startAt(p, p.blockPosition());
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "开始围 5x5 院子（南面留门洞）" : "材料不够或已在围"), false);
                            return ok ? 1 : 0;
                        }))
                        .then(Commands.literal("tidy").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = Tidy.get().start(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "开始把多余的东西收进箱子" : "附近没有箱子"), false);
                            return ok ? 1 : 0;
                        }))
                        .then(Commands.literal("explore").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = com.dshmc.brain.BrainRunner.exploreUnknown(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "去没探索过的区块走走" : "附近没有合适的未探索方向"), false);
                            return ok ? 1 : 0;
                        }))
                        .then(Commands.literal("plan").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            long tod = p.level().getDayTime() % 24000L;
                            var phase = com.dshmc.brain.Schedule.phaseOf(tod);
                            var slot = com.dshmc.brain.Schedule.slotFor(phase);
                            var f = com.dshmc.brain.Snapshot.read(p, 0, java.util.Map.of());
                            String msg = "时段=" + phase + " dayTime=" + tod
                                    + " 建议=" + slot.preferredGoal() + "（" + slot.note() + "）"
                                    + " 权重示例=mine_iron×"
                                    + com.dshmc.brain.Schedule.weightMultiplier(phase, "mine_iron")
                                    + " 户外安全=" + com.dshmc.brain.Schedule.outdoorSafe(
                                            phase, f.isNight(), f.hostileDist());
                            ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
                            return 1;
                        }))
                        .then(Commands.literal("explored").executes(ctx -> {
                            var ex = com.dshmc.brain.Exploration.get();
                            String msg = "已探索区块=" + ex.visitedCount()
                                    + " 最近路标=" + ex.recentWaypoints(5);
                            ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
                            return 1;
                        }))
                        .then(Commands.literal("bridge").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = ServerActions.bridgeAhead(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "搭了一格桥" : "搭不了（没缺口/没材料）"), false);
                            return ok ? 1 : 0;
                        }))
                        .then(Commands.literal("probe")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p != null) com.dshmc.server.WallProbe.get().forceNext();
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    com.dshmc.server.WallProbe.get().status()), false);
                            return 1;
                        }))
                .then(Commands.literal("shelter")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = Shelter.get().start(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "开始围庇护所" : "围不了：" + Shelter.get().status()), false);
                            return ok ? 1 : 0;
                        })
                        .then(Commands.literal("status").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    Shelter.get().status()), false);
                            return 1;
                        }))
                        .then(Commands.literal("stop").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            Shelter.get().stop(p);
                            ctx.getSource().sendSuccess(() -> Component.literal("已停止"), false);
                            return 1;
                        })))
                .then(Commands.literal("mine")
                        .executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    com.dshmc.server.Miner.get().status()), false);
                            return 1;
                        })
                        .then(Commands.literal("status").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    com.dshmc.server.Miner.get().status()), false);
                            return 1;
                        }))
                        .then(Commands.literal("stop").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            com.dshmc.server.Miner.get().stop(p);
                            ctx.getSource().sendSuccess(() -> Component.literal("已停止下矿"), false);
                            return 1;
                        }))
                        .then(Commands.argument("ore", StringArgumentType.word())
                                .executes(ctx -> {
                                    FakePlayer p = requirePlayer(ctx.getSource());
                                    if (p == null) return 0;
                                    String ore = StringArgumentType.getString(ctx, "ore");
                                    boolean ok = com.dshmc.server.Miner.get().start(p, ore, 3);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            ok ? "开始下矿：" + com.dshmc.server.Miner.get().status()
                                                    : "下不了矿：" + com.dshmc.server.Miner.get().status()),
                                            false);
                                    return ok ? 1 : 0;
                                })))
                .then(Commands.literal("climb").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = ServerActions.startPillar(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "开始垫方块爬高" : "爬不了：" + (ServerActions.isTrapped(p)
                                            ? "没有可垫的方块或头顶不够" : "现在没被困住")), false);
                            return ok ? 1 : 0;
                        }))
                .then(Commands.literal("farm")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = Farmer.get().start(p);
                            String msg = ok ? "开始种田（3×3：8 格小麦 + 中间水）"
                                    : "开不了工：" + Farmer.get().status();
                            ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
                            return ok ? 1 : 0;
                        })
                        .then(Commands.literal("status").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    Farmer.get().status() + "｜日常="
                                            + (com.dshmc.brain.BrainRunner.isFarmLoop()
                                                    ? "开" : "关")), false);
                            return 1;
                        }))
                        .then(Commands.literal("loop")
                                .executes(ctx -> {
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "农场日常：" + (com.dshmc.brain.BrainRunner.isFarmLoop()
                                                    ? "开" : "关")), false);
                                    return 1;
                                })
                                .then(Commands.literal("on").executes(ctx -> {
                                    com.dshmc.brain.BrainRunner.setFarmLoop(true);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "农场日常：开（白天状态好就每 10 分钟巡一次）"), false);
                                    return 1;
                                }))
                                .then(Commands.literal("off").executes(ctx -> {
                                    com.dshmc.brain.BrainRunner.setFarmLoop(false);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "农场日常：关"), false);
                                    return 1;
                                })))
                        .then(Commands.literal("stop").executes(ctx -> {
                            Farmer.get().reset();
                            ctx.getSource().sendSuccess(() -> Component.literal("已停止种田"), false);
                            return 1;
                        })))
                .then(Commands.literal("build")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = HouseBuilder.get().start(p);
                            String msg = ok ? "开始盖房子（约 55 块木板 + 1 门）"
                                    : "开不了工：" + HouseBuilder.get().status();
                            ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
                            return ok ? 1 : 0;
                        })
                        .then(Commands.literal("status").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    HouseBuilder.get().status()), false);
                            return 1;
                        }))
                        .then(Commands.literal("stop").executes(ctx -> {
                            HouseBuilder.get().reset();
                            ctx.getSource().sendSuccess(() -> Component.literal("已停止盖屋"), false);
                            return 1;
                        })))
                .then(Commands.literal("sleep")
                        .executes(ServerCommands::sleepCmd))
                .then(Commands.literal("interact")
                        .executes(ServerCommands::interactCmd))
                // K3 记忆（家/死亡点/容器/资源点）
                .then(Commands.literal("memory")
                        .executes(ctx -> {
                            var mem = com.dshmc.brain.Memory.get();
                            var last = mem.lastDeath();
                            var c = FakePlayer.current() == null ? null
                                    : mem.nearestContainer(FakePlayer.current(), 64);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "§e记忆 " + mem.describe()
                                            + (last == null ? "" : " §7最近死亡 @" + last.x() + "," + last.y() + "," + last.z())
                                            + (c == null ? "" : " §7最近容器 @" + c.toShortString())), false);
                            return 1;
                        })
                        .then(Commands.literal("clear").executes(ctx -> {
                            com.dshmc.brain.Memory.get().clear();
                            ctx.getSource().sendSuccess(() -> Component.literal("§a记忆已清空"), false);
                            return 1;
                        })))
                // 动机层（docs/THESIS.md §11）：凭依对象 / 法典 / 执念
                .then(Commands.literal("motive")
                        .then(Commands.literal("list")
                                .executes(ctx -> {
                                    var store = com.dshmc.brain.MotiveStore.get();
                                    store.load();
                                    StringBuilder sb = new StringBuilder("§e动机 ");
                                    sb.append("anchor=").append(store.anchors().size())
                                            .append(" code=").append(store.codes().size())
                                            .append(" obsession=").append(store.obsessions().size());
                                    for (var a : store.anchors()) {
                                        sb.append("\n§7anchor ").append(a.kind())
                                                .append(" @").append(a.x()).append(",").append(a.y())
                                                .append(",").append(a.z());
                                    }
                                    for (var c : store.codes()) {
                                        sb.append("\n§7code ").append(c.kind()).append(" ")
                                                .append(c.goal()).append(" when=").append(c.condition());
                                    }
                                    for (var o : store.obsessions()) {
                                        sb.append("\n§7obsession ").append(o.title())
                                                .append(" goal=").append(o.goal())
                                                .append(" ").append(o.progress()).append("/")
                                                .append(o.target()).append(o.done() ? " §a√" : "");
                                    }
                                    ctx.getSource().sendSuccess(() -> Component.literal(sb.toString()), false);
                                    return 1;
                                }))
                        .then(Commands.literal("stats").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            String s = Stats.summary(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(s), false);
                            return 1;
                        }))
                        .then(Commands.literal("light").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = HomeLight.get().start(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "开始给家里点火把" : "点灯失败：" + HomeLight.get().status()), false);
                            return ok ? 1 : 0;
                        }))
                        .then(Commands.literal("mood").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "心情：" + com.dshmc.brain.Mood.describe()), false);
                            return 1;
                        }))
                        .then(Commands.literal("camp")
                        .executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            if (p == null) return 0;
                            boolean ok = BaseCamp.get().start(p);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? "开始摆露天基地" : "基地开工失败：" + BaseCamp.get().status()), false);
                            return ok ? 1 : 0;
                        })
                        .then(Commands.literal("status").executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    BaseCamp.get().status()), false);
                            return 1;
                        }))
                        .then(Commands.literal("stop").executes(ctx -> {
                            FakePlayer p = requirePlayer(ctx.getSource());
                            BaseCamp.get().stop(p);
                            ctx.getSource().sendSuccess(() -> Component.literal("基地收工"), false);
                            return 1;
                        })))
                        .then(Commands.literal("home")
                                .executes(ctx -> {
                                    FakePlayer p = requirePlayer(ctx.getSource());
                                    if (p == null) return 0;
                                    com.dshmc.brain.MotiveStore.get()
                                            .setHome(p.getBlockX(), p.getBlockY(), p.getBlockZ());
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "§a家的锚点已设 @" + p.getBlockX() + "," + p.getBlockY()
                                                    + "," + p.getBlockZ()), false);
                                    return 1;
                                }))
                        .then(Commands.literal("clear")
                                .executes(ctx -> {
                                    com.dshmc.brain.MotiveStore.get().clear();
                                    ctx.getSource().sendSuccess(
                                            () -> Component.literal("§a动机已清空"), false);
                                    return 1;
                                }))
                        .then(Commands.literal("observe")
                                .then(Commands.argument("title", StringArgumentType.word())
                                        .then(Commands.argument("goal", StringArgumentType.word())
                                                .then(Commands.argument("metric", StringArgumentType.word())
                                                        .then(Commands.argument("target",
                                                                        IntegerArgumentType.integer(1))
                                                                .executes(ctx -> {
                                                                    String title = StringArgumentType.getString(ctx, "title");
                                                                    String goal = StringArgumentType.getString(ctx, "goal");
                                                                    String metric = StringArgumentType.getString(ctx, "metric");
                                                                    int target = IntegerArgumentType.getInteger(ctx, "target");
                                                                    com.dshmc.brain.MotiveStore.get()
                                                                            .addObsession(title, goal, metric, target);
                                                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                                                            "§a执念：" + title + "（" + goal + " / " + metric
                                                                                    + " → " + target + "）"), false);
                                                                    return 1;
                                                                }))))))
                        .then(Commands.literal("code")
                                .then(Commands.argument("kind", StringArgumentType.word())
                                        .then(Commands.argument("goal", StringArgumentType.word())
                                                .executes(ctx -> addCode(ctx, "always"))
                                                .then(Commands.argument("condition",
                                                                StringArgumentType.word())
                                                        .executes(ctx -> addCode(ctx,
                                                                StringArgumentType.getString(ctx, "condition"))))))))
                // 自检：把"人工挂着看她做"变成一行 PASS/FAIL（docs/TESTING.md）
                .then(Commands.literal("selftest")
                        .then(Commands.argument("names", StringArgumentType.greedyString())
                                .executes(ctx -> {
                                    String names = StringArgumentType.getString(ctx, "names");
                                    SelfTest.start(names);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "§a开始自检：" + names + "（结果看日志 [SELFTEST]）"), true);
                                    return 1;
                                }))
                        .executes(ctx -> {
                            ctx.getSource().sendFailure(Component.literal(
                                    "用法：/dshmc selftest pickup,walk,astar-budget,nofreeze"));
                            return 0;
                        })));
        Log.info("已注册 /dshmc 指令");
    }

    /** /dshmc motive code <forbid|require> <goal> [condition] */
    private static int addCode(CommandContext<CommandSourceStack> ctx, String condition) {
        String kind = StringArgumentType.getString(ctx, "kind");
        String goal = StringArgumentType.getString(ctx, "goal");
        if (!"forbid".equals(kind) && !"require".equals(kind)) {
            ctx.getSource().sendFailure(Component.literal("kind 只能是 forbid / require"));
            return 0;
        }
        com.dshmc.brain.MotiveStore.get().addCode(kind, goal, condition, "人工设定");
        ctx.getSource().sendSuccess(() -> Component.literal(
                "§a法典：" + kind + " " + goal + "（condition=" + condition + "）"), false);
        return 1;
    }

    /** /dshmc follow [name] */
    private static int followCmd(CommandContext<CommandSourceStack> ctx, String name) {
        FakePlayer p = requirePlayer(ctx.getSource());
        if (p == null) return 0;
        boolean ok = ServerInteract.followNearestPlayer(p, name);
        ctx.getSource().sendSuccess(() -> Component.literal(
                ok ? "§a开始跟着 " + (name == null ? "最近的玩家" : name) : "§c附近没有玩家 / 找不到路"), false);
        return ok ? 1 : 0;
    }

    /** /dshmc craft <item> [count] */
    private static int craftCmd(CommandContext<CommandSourceStack> ctx, int count) {
        FakePlayer p = requirePlayer(ctx.getSource());
        if (p == null) return 0;
        String item = StringArgumentType.getString(ctx, "item").replace("minecraft:", "");
        int made = com.dshmc.bridge.ServerCraft.craftWithDeps(
                ctx.getSource().getServer(), p, item, count);
        ctx.getSource().sendSuccess(() -> Component.literal(
                made > 0 ? "§a合成 " + item + " ×" + made : "§c材料不够/没有配方"), false);
        return made > 0 ? 1 : 0;
    }

    /** /dshmc chest take|put <item> [count] */
    /** /dshmc sleep：找最近的床躺下 */
    private static int sleepCmd(CommandContext<CommandSourceStack> ctx) {
        FakePlayer p = requirePlayer(ctx.getSource());
        if (p == null) return 0;
        var bed = com.dshmc.brain.Memory.get().nearestBed(p, 64);
        if (bed == null) bed = ServerInteract.nearestBed(p, 24);
        if (bed == null) {
            ctx.getSource().sendSuccess(() -> Component.literal("§c附近没有床"), false);
            return 0;
        }
        BlockPos b = bed;
        boolean ok = ServerInteract.sleepInBed(p, b);
        ctx.getSource().sendSuccess(() -> Component.literal(ok
                ? "§a躺下了 @ " + b.toShortString()
                : "§c现在不能睡（白天/有怪/太远）"), false);
        return ok ? 1 : 0;
    }

    /** /dshmc interact：列出附近可交互方块 */
    private static int interactCmd(CommandContext<CommandSourceStack> ctx) {
        FakePlayer p = requirePlayer(ctx.getSource());
        if (p == null) return 0;
        var list = ServerInteract.interactablesNearby(p, 12);
        if (list.isEmpty()) {
            ctx.getSource().sendSuccess(() -> Component.literal("§7附近没有可交互方块"), false);
            return 1;
        }
        StringBuilder sb = new StringBuilder("§e附近可交互（" + list.size() + "）：");
        for (int i = 0; i < Math.min(10, list.size()); i++) {
            BlockPos q = list.get(i);
            sb.append(" ").append(net.minecraft.core.registries.BuiltInRegistries.BLOCK
                    .getKey(p.level().getBlockState(q).getBlock()).getPath())
                    .append("@").append(q.toShortString());
        }
        ctx.getSource().sendSuccess(() -> Component.literal(sb.toString()), false);
        return 1;
    }

    private static int chestCmd(CommandContext<CommandSourceStack> ctx, String dir, int count) {
        FakePlayer p = requirePlayer(ctx.getSource());
        if (p == null) return 0;
        String item = StringArgumentType.getString(ctx, "item").replace("minecraft:", "");
        net.minecraft.core.BlockPos pos = ServerInteract.nearestContainer(p, 8);
        if (pos == null) {
            ctx.getSource().sendFailure(Component.literal("8 格内没有容器（箱子/木桶/熔炉）"));
            return 0;
        }
        int n = "take".equals(dir) ? ServerInteract.withdraw(p, pos, item, count)
                : ServerInteract.deposit(p, pos, item, count);
        if (n > 0) com.dshmc.brain.Memory.get().noteContainer(pos, "chest");
        ctx.getSource().sendSuccess(() -> Component.literal(
                (n > 0 ? "§a" : "§7") + dir + " " + item + " ×" + n + " @" + pos.toShortString()), false);
        return n > 0 ? 1 : 0;
    }

    /** /dshmc chest list */
    private static int chestListCmd(CommandContext<CommandSourceStack> ctx) {
        FakePlayer p = requirePlayer(ctx.getSource());
        if (p == null) return 0;
        net.minecraft.core.BlockPos pos = ServerInteract.nearestContainer(p, 8);
        if (pos == null) {
            ctx.getSource().sendFailure(Component.literal("8 格内没有容器"));
            return 0;
        }
        var items = ServerInteract.listContainer(p, pos);
        ctx.getSource().sendSuccess(() -> Component.literal(
                "§e" + pos.toShortString() + " §7" + (items.isEmpty() ? "空" : String.join(", ", items))), false);
        return 1;
    }

    /** /dshmc furnace put|take [item] [count] */
    private static int furnaceCmd(CommandContext<CommandSourceStack> ctx, String dir,
                                  String item, int count) {
        FakePlayer p = requirePlayer(ctx.getSource());
        if (p == null) return 0;
        String id = item == null ? null : item.replace("minecraft:", "");
        int n = "put".equals(dir) ? ServerInteract.furnacePut(p, id, count)
                : ServerInteract.furnaceTake(p, id, count);
        if (n > 0) {
            var fp = ServerInteract.nearestFurnacePos(p, 8);
            if (fp != null) com.dshmc.brain.Memory.get().noteContainer(fp, "furnace");
        }
        ctx.getSource().sendSuccess(() -> Component.literal(
                (n > 0 ? "§a" : "§7") + "furnace " + dir + " ×" + n + " | "
                        + ServerInteract.furnaceStatus(p)), false);
        return n > 0 ? 1 : 0;
    }

    /** /dshmc furnace smelt <item> [n]：走完整熔炼状态机 */
    private static int furnaceSmeltCmd(CommandContext<CommandSourceStack> ctx, String item, int count) {
        FakePlayer p = requirePlayer(ctx.getSource());
        if (p == null) return 0;
        String id = item == null ? null : item.replace("minecraft:", "");
        boolean ok = com.dshmc.brain.Smelt.get().start(p, id, count);
        ctx.getSource().sendSuccess(() -> Component.literal(ok
                ? "§a开始熔炼 " + id + " x" + count + "（" + com.dshmc.server.ServerInteract.furnaceStatus(p) + "）"
                : "§c不能熔炼：附近没熔炉 / 没原料 / 没燃料"), false);
        return ok ? 1 : 0;
    }

    /** /dshmc trace on|off */
    private static int traceCmd(CommandContext<CommandSourceStack> ctx, boolean on) {
        var cfg = com.dshmc.config.UserConfig.get();
        cfg.debug.trace = on;
        cfg.markDirty();
        com.dshmc.bridge.Trace.setEnabledRuntime(on);
        ctx.getSource().sendSuccess(() -> Component.literal(
                "§a语料 " + (on ? "开启" : "关闭") + "（debug.trace=" + on + "）"), false);
        return 1;
    }

    private static FakePlayer requirePlayer(CommandSourceStack src) {        FakePlayer p = FakePlayer.current();
        if (p == null || p.isRemoved()) {
            src.sendFailure(Component.literal("没有假玩家，先 /dshmc spawn"));
            return null;
        }
        return p;
    }

    private static int spawnHere(CommandSourceStack src, String name) {
        var server = src.getServer();
        ServerPlayer near = src.getPlayer();
        ServerLevel level;
        double x;
        double y;
        double z;
        if (near != null) {
            level = (ServerLevel) near.level();
            x = near.getX() + 1.5;
            y = near.getY();
            z = near.getZ();
        } else {
            level = server.overworld();
            var shared = level.getSharedSpawnPos();
            x = shared.getX() + 0.5;
            y = shared.getY();
            z = shared.getZ() + 0.5;
        }
        FakePlayer p = FakePlayer.spawn(server, name, level, x, y, z);
        if (p == null) {
            src.sendFailure(Component.literal("假玩家生成失败，看日志"));
            return 0;
        }
        src.sendSuccess(() -> Component.literal("§a已生成假玩家 " + p.getGameProfile().getName()
                + " §7@" + (int) x + "," + (int) y + "," + (int) z), true);
        return 1;
    }
}
