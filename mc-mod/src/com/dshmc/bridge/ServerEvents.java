package com.dshmc.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/**
 * 服务端感知层。
 *
 * 为什么需要它（而不是只靠客户端 mod）：
 *   · 服务端有**权威**世界状态：全量玩家数据、时间、天气、难度；
 *   · 服务端有**原生事件**：谁说话了、谁挖了方块、谁受伤了 —— 不用轮询客户端快照；
 *   · 服务端不需要有人开着客户端，也能知道世界里发生了什么。
 *
 * 设计：事件进环形缓冲（带自增 seq），HTTP 只读缓存快照。
 * 所有 Minecraft 状态读取都在**服务端 tick 线程**完成，HTTP 线程只读不可变字符串，
 * 避免跨线程访问世界数据。
 */
@EventBusSubscriber(modid = DshMcMod.MODID)
public final class ServerEvents {

    private ServerEvents() {}

    /** 当前服务端实例（只在服务端 tick 线程读写） */
    private static volatile MinecraftServer server;
    /** 最近一次生成的 state JSON（HTTP 线程只读这个字符串） */
    private static volatile String stateJson = "{\"ok\":false,\"error\":\"server not started\"}";

    private static final int MAX_EVENTS = 512;
    private static final Deque<JsonObject> events = new ArrayDeque<>();
    private static final AtomicLong seq = new AtomicLong(0);

    /** 服务端实例（桥的指令端点需要往服务端线程投递任务） */
    public static MinecraftServer server() {
        return server;
    }

    public static long currentSeq() {
        return seq.get();
    }

    /** 取 since 之后的事件（线程安全，返回拷贝） */
    public static JsonArray eventsSince(long since) {
        JsonArray out = new JsonArray();
        synchronized (events) {
            for (JsonObject e : events) {
                if (e.get("seq").getAsLong() > since) out.add(e.deepCopy());
            }
        }
        return out;
    }

    private static void push(String kind, java.util.function.Consumer<JsonObject> filler) {
        JsonObject o = new JsonObject();
        o.addProperty("seq", seq.incrementAndGet());
        o.addProperty("t", System.currentTimeMillis());
        o.addProperty("kind", kind);
        try {
            filler.accept(o);
        } catch (Throwable ignored) {
            // 事件填充失败不能影响服务端
        }
        synchronized (events) {
            events.addLast(o);
            while (events.size() > MAX_EVENTS) events.removeFirst();
        }
        // 语料：所有原生事件顺手落一份（一处接线，覆盖 chat/blockBreak/damage/join/leave）
        try {
            Trace.event(kind, o.deepCopy());
        } catch (Throwable ignored) {
        }
    }

    /* ------------------------------------------------------------ 生命周期 --- */

    @SubscribeEvent
    public static void onServerStarted(ServerStartedEvent e) {
        server = e.getServer();
        // 🔴 非 bot 进程直接休眠：不启 HTTP 桥、不生成假玩家、不构建状态。
        //    以前这些无条件运行，而单人世界的服务端和客户端同一个线程 ——
        //    玩家的按键因此要按住一两秒才响应。
        if (!Config.ACTIVE) {
            Log.info("DSHMC 休眠中（未启用 bot 模式）—— /dshmc 指令可用，但不会自动做任何事");
            return;
        }
        ServerBridge.start();
        Log.info("服务端桥已启动");
        // 策略语料（默认关；-Ddshmc.trace 或 config.debug.trace 打开）
        try {
            Trace.init(server);
        } catch (Throwable t) {
            Log.warn("语料记录器启动失败：" + t);
        }
        // K3 记忆（家/死亡点/容器/资源点）与动机层：都从 <gameDir>/dshmc 加载
        try {
            com.dshmc.brain.Memory.get().load();
        } catch (Throwable t) {
            Log.warn("记忆层加载失败：" + t);
        }
        // 动机层：从 <gameDir>/dshmc/motives.json 加载（没有就是空集）
        try {
            com.dshmc.brain.MotiveStore.get().load();
        } catch (Throwable t) {
            Log.warn("动机层加载失败：" + t);
        }
        // home anchor：没有就设到世界出生点（否则 return_home 的目标是"空"，死亡循环也难有家可回）
        try {
            if (com.dshmc.brain.MotiveStore.get().homeAnchor() == null) {
                var spawn = e.getServer().overworld().getSharedSpawnPos();
                com.dshmc.brain.MotiveStore.get().setHome(spawn.getX(), spawn.getY(), spawn.getZ());
                Log.info("[HOME] 启动时自动设 home=" + spawn.toShortString());
            }
        } catch (Throwable t) {
            Log.warn("home anchor 初始化失败：" + t);
        }
        // M4 混合策略：有 policy.json 才加载并接管 survive（没有就纯规则）
        try {
            com.dshmc.server.PolicyRuntime.get().loadIfPresent();
        } catch (Throwable t) {
            Log.warn("策略加载失败：" + t);
        }
        // 对话记忆：从 <gameDir>/dshmc/say_memory.json 读回（没有就不存在）
        try {
            Say.get().loadMemory(Say.defaultMemoryPath());
        } catch (Throwable t) {
            Log.warn("对话记忆加载失败：" + t);
        }
        // 🔴 进世界自动生成假玩家（-Ddshmc.autoSpawn=true）。
        //    她要"本来就在"才对 —— 每次手动敲 /dshmc spawn 不像一个真玩家。
        //    也顺带解决"没有 DSH 插件时没法远程触发"的问题。
        if (Boolean.parseBoolean(System.getProperty("dshmc.autoSpawn", "false"))) {
            try {
                // 🔴 默认不能和玩家账号同名：同名会让玩家自己进不来（"此名称已被占用"）。
                String name = System.getProperty("dshmc.fakeName", "Sakura");
                var level = server.overworld();
                var sp = level.getSharedSpawnPos();
                com.dshmc.server.FakePlayer.spawn(server, name, level,
                        sp.getX() + 0.5, sp.getY(), sp.getZ() + 0.5);
            } catch (Throwable t) {
                Log.warn("自动生成假玩家失败：" + t);
            }
        }
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent e) {
        try {
            com.dshmc.swarm.SwarmRuntime.get().stop();
        } catch (Throwable ignored) {
        }
        ServerBridge.stop();
        try {
            Say.get().shutdown();
        } catch (Throwable ignored) {
        }
        try {
            com.dshmc.brain.MotiveStore.get().save();
        } catch (Throwable ignored) {
        }
        try {
            Say.get().saveMemory(Say.defaultMemoryPath());
        } catch (Throwable ignored) {
        }
        try {
            com.dshmc.brain.Exploration.get().save(
                    net.neoforged.fml.loading.FMLPaths.GAMEDIR.get()
                            .resolve("dshmc").resolve("explored.json"));
        } catch (Throwable ignored) {
        }
        try {
            Trace.shutdown();
        } catch (Throwable ignored) {
        }
        server = null;
        stateJson = "{\"ok\":false,\"error\":\"server stopping\"}";
        Log.info("服务端桥已停止");
    }

    /** 每 10 tick 重建一次快照缓存（约 0.5 秒），HTTP 只读字符串 */
    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post e) {
        if (!Config.ACTIVE) return;
        MinecraftServer s = server;
        if (s == null) return;
        // 蜂群/多 bot：自己管理决策间隔，必须每 tick 推进（不能放在 10-tick 快照节流后面）
        try {
            com.dshmc.swarm.SwarmRuntime.get().tick();
        } catch (Throwable t) {
            Log.warn("SwarmRuntime tick 失败：" + t);
        }
        if (s.getTickCount() % 10 != 0) return;
        try {
            stateJson = buildState(s);
        } catch (Throwable t) {
            Log.error("构建服务端状态失败", t);
        }
    }

    public static String stateJson() {
        return stateJson;
    }

    private static String buildState(MinecraftServer s) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        o.addProperty("t", System.currentTimeMillis());
        o.addProperty("tickCount", s.getTickCount());
        o.addProperty("playerCount", s.getPlayerCount());
        o.addProperty("maxPlayers", s.getMaxPlayers());
        try {
            o.addProperty("difficulty", String.valueOf(s.getWorldData().getDifficulty()));
        } catch (Throwable ignored) {
        }
        try {
            var level = s.overworld();
            if (level != null) {
                o.addProperty("dayTime", level.getDayTime());
                o.addProperty("isRaining", level.isRaining());
                o.addProperty("isDay", level.isDay());
            }
        } catch (Throwable ignored) {
        }

        JsonArray players = new JsonArray();
        for (ServerPlayer p : s.getPlayerList().getPlayers()) {
            JsonObject po = new JsonObject();
            try {
                po.addProperty("name", p.getName().getString());
                po.addProperty("uuid", p.getUUID().toString());
                po.addProperty("x", Math.round(p.getX() * 100) / 100.0);
                po.addProperty("y", Math.round(p.getY() * 100) / 100.0);
                po.addProperty("z", Math.round(p.getZ() * 100) / 100.0);
                po.addProperty("yaw", Math.round(p.getYRot() * 100) / 100.0);
                po.addProperty("pitch", Math.round(p.getXRot() * 100) / 100.0);
                po.addProperty("health", p.getHealth());
                po.addProperty("food", p.getFoodData().getFoodLevel());
                po.addProperty("dimension", p.level().dimension().location().toString());
                po.addProperty("gameMode", p.gameMode.getGameModeForPlayer().getName());
                po.addProperty("op", s.getPlayerList().isOp(p.getGameProfile()));
            } catch (Throwable ignored) {
            }
            players.add(po);
        }
        o.add("players", players);
        o.addProperty("eventSeq", seq.get());
        return o.toString();
    }

    /* ---------------------------------------------------------------- 事件 --- */

    @SubscribeEvent
    public static void onChat(ServerChatEvent e) {
        String from = e.getPlayer().getName().getString();
        String raw = e.getMessage().getString();
        push("chat", o -> {
            o.addProperty("from", from);
            o.addProperty("text", raw);
        });
        try {
            Say.get().onChat(e.getPlayer(), from, raw);
        } catch (Throwable t) {
            Log.warn("[SAY] 处理聊天失败：" + t);
        }

        // 🔴 游戏内下任务：以 "!" 开头的聊天会被当成给机器人的指令。
        //    单人世界/内置服务器里，服务端和客户端同一个 JVM，所以这里塞进队列，
        //    由客户端线程的 CommandExecutor.tick 取出来交给 Baritone。
        //    用 "!" 前缀是为了不把普通聊天误当命令。
        if (raw != null && Config.ACTIVE) {
            String t = raw.trim();
            if (t.startsWith("!")) {
                String body = t.substring(1).trim();
                if (!body.isEmpty()) {
                    // 🔴 先试配置指令（!config / !set / !brain / !owner）——
                    //    这些不需要 DSH 在跑，直接改本地配置；剩下的才当任务排进队列。
                    //    ⚠️ ChatCommands 里 import 了客户端类（Minecraft），**专用服上
                    //    加载它会 NoClassDefFoundError** —— 所以只在客户端侧调用。
                    boolean handled = false;
                    if (net.neoforged.fml.loading.FMLEnvironment.dist
                            == net.neoforged.api.distmarker.Dist.CLIENT) {
                        handled = com.dshmc.config.ChatCommands.handle(body);
                    }
                    if (handled) {
                        Log.info("游戏内配置指令（来自 " + from + "）：" + body);
                    } else {
                        taskQueue.add(body);
                        Log.info("收到游戏内任务（来自 " + from + "）：" + body);
                    }
                }
            }
        }
    }

    /** 待执行的游戏内任务（客户端线程消费） */
    private static final java.util.Queue<String> taskQueue = new java.util.concurrent.ConcurrentLinkedQueue<>();

    public static String pollTask() {
        return taskQueue.poll();
    }

    @SubscribeEvent
    public static void onBlockBreak(BlockEvent.BreakEvent e) {
        if (!(e.getPlayer() instanceof ServerPlayer sp)) return;
        push("blockBreak", o -> {
            o.addProperty("player", sp.getName().getString());
            o.addProperty("x", e.getPos().getX());
            o.addProperty("y", e.getPos().getY());
            o.addProperty("z", e.getPos().getZ());
            o.addProperty("block", net.minecraft.core.registries.BuiltInRegistries.BLOCK
                    .getKey(e.getState().getBlock()).toString());
        });
    }

    @SubscribeEvent
    public static void onDamage(LivingDamageEvent.Post e) {
        push("damage", o -> {
            o.addProperty("entity", net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE
                    .getKey(e.getEntity().getType()).toString());
            o.addProperty("amount", e.getNewDamage());
            if (e.getEntity() instanceof ServerPlayer sp) {
                o.addProperty("player", sp.getName().getString());
            }
        });
    }

    @SubscribeEvent
    public static void onJoin(PlayerEvent.PlayerLoggedInEvent e) {
        push("join", o -> {
            if (e.getEntity() instanceof ServerPlayer sp) {
                o.addProperty("player", sp.getName().getString());
            }
        });
    }

    @SubscribeEvent
    public static void onLeave(PlayerEvent.PlayerLoggedOutEvent e) {
        push("leave", o -> {
            if (e.getEntity() instanceof ServerPlayer sp) {
                o.addProperty("player", sp.getName().getString());
            }
        });
    }
}
