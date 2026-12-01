package com.dshmc.server;

import com.dshmc.bridge.Log;
import com.mojang.authlib.GameProfile;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.players.GameProfileCache;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;

/**
 * 假玩家 —— 一个没有客户端连着的真玩家。
 *
 * 这不是"模拟"玩家：它继承 {@link ServerPlayer}，通过
 * `playerList.placeNewPlayer(...)` 注册进玩家列表，所以
 * 进 TAB、有皮肤、能被看见、能被怪打、血会掉、能开箱子、能合成，
 * 全部走原版逻辑 —— 因为对服务端来说它就是玩家。
 *
 * 好处：**不需要开游戏窗口**。没有窗口就没有抢鼠标、没有 1.6GB 显存。
 *
 * 参考：Gu-ZT/Curtain 的 EntityPlayerMPFake（NeoForge 1.21）。
 * 这里只做最小版本：造出来、站住、能被移除。动作层在 {@link ServerActions}。
 */
public class FakePlayer extends ServerPlayer {

    /** 假玩家在场时的单例（目前只支持一个；多开再说） */
    private static FakePlayer current = null;

    private FakePlayer(MinecraftServer server, ServerLevel level, GameProfile profile,
                       ClientInformation clientInfo) {
        super(server, level, profile, clientInfo);
    }

    public static FakePlayer current() {
        return current;
    }

    /**
     * 造一个假玩家并放进世界。
     *
     * @return 成功返回实例；失败返回 null（原因已写日志）
     */
    public static FakePlayer spawn(MinecraftServer server, String username,
                                   ServerLevel level, double x, double y, double z) {
        if (current != null && !current.isRemoved()) {
            Log.warn("已经有假玩家在场（" + current.getGameProfile().getName() + "），先 despawn");
            return current;
        }
        try {
            String name = (username == null || username.isBlank()) ? "Sakura" : username.trim();
            UUID uuid = offlineUuid(name);
            // 🔴 用**只看缓存**的版本：绝不联网、绝不阻塞。
            //    以前这里叫 resolveProfile() 里的 .get(12, SECONDS)，
            //    生成假玩家会把服务端主线程卡最多 12 秒 —— 整个游戏定住。
            GameProfile profile = SkinResolver.cachedOrOffline(name, uuid);

            // cookie 里的 profile 是占位，真正的身份由 placeNewPlayer 传入的 instance 决定
            CommonListenerCookie cookie =
                    CommonListenerCookie.createInitial(new GameProfile(UUID.randomUUID(), "dshmc-mock"), false);

            FakePlayer p = new FakePlayer(server, level, profile, cookie.clientInformation());
            server.getPlayerList().placeNewPlayer(new FakeClientConnection(PacketFlow.SERVERBOUND), p, cookie);

            // placeNewPlayer 会把人放在世界出生点；这里挪到指定位置
            p.teleportTo(level, x, y, z, 0f, 0f);
            p.setHealth(20.0f);
            p.unsetRemoved();
            // 皮肤层全开（否则别人看到的是默认皮肤）
            p.entityData.set(DATA_PLAYER_MODE_CUSTOMISATION, (byte) 0x7f);

            current = p;
            Log.info("假玩家已生成：" + name + " @" + (int) x + "," + (int) y + "," + (int) z
                    + " 维度 " + level.dimension().location());
            // 皮肤异步补：现在先用缓存/离线外观，拉回真皮肤再广播一次
            resolveSkinLater(server, p, name);
            return p;
        } catch (Throwable t) {
            Log.warn("生成假玩家失败：" + t);
            t.printStackTrace();
            return null;
        }
    }

    /**
     * 异步拉皮肤，拉回来后补到 GameProfile 上并广播一次 player-info。
     *
     * 为什么要广播：皮肤属性随 `ClientboundPlayerInfoUpdatePacket` 下发，
     * 生成时发的是旧属性。改完 GameProfile 必须**再发一次**，客户端才会重画。
     * 整个补丁在服务端线程上执行（`server.execute`），不碰并发。
     */
    private static void resolveSkinLater(MinecraftServer server, FakePlayer p, String name) {
        final UUID offline = offlineUuid(name);
        // 🔴 皮肤从哪个账号取：默认用自己的名字；但假玩家改名后仍要穿原账号的皮肤，
        //    所以允许 -Ddshmc.skinFrom=<账号名> 覆盖。名字和身份是两回事：
        //    名字不能和在线玩家重复，皮肤属性却可以直接借。
        final String skinFrom = System.getProperty("dshmc.skinFrom", name);
        SkinResolver.resolve(skinFrom, offline).thenAccept(opt -> {
            if (opt.isEmpty()) return;
            GameProfile real = opt.get();
            server.execute(() -> {
                try {
                    if (p.isRemoved()) return;
                    GameProfile target = p.getGameProfile();
                    // 同账号在线时保留离线 UUID（避免重复登录踢人），只借属性
                    boolean clash = server.getPlayerList().getPlayer(real.getId()) != null
                            && !real.getId().equals(target.getId());
                    copyProperties(real, target);
                    if (!clash && !real.getId().equals(target.getId())) {
                        Log.info("皮肤补丁：" + name + " 的 UUID 与假玩家不同，保留离线身份，只换皮肤属性");
                    }
                    server.getPlayerList().broadcastAll(
                            new net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket(
                                    net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER,
                                    p));
                    Log.info("皮肤补丁：已补上 " + name + " 的皮肤并广播 → " + SkinResolver.describeSkin(target));
                } catch (Throwable t) {
                    Log.warn("补皮肤失败：" + t);
                }
            });
        });
    }

    /** 把假玩家从世界里拿走 */
    public static void despawn(MinecraftServer server) {
        FakePlayer p = current;
        current = null;
        if (p == null) return;
        try {
            server.getPlayerList().remove(p);
            Log.info("假玩家已移除：" + p.getGameProfile().getName());
        } catch (Throwable t) {
            Log.warn("移除假玩家失败：" + t);
        }
    }

    /**
    /**
     * 解析一个**带皮肤**的 GameProfile。
     *
     * 🔴 皮肤不是靠 UUID 查的，是靠 profile 的 `textures` 属性。客户端只读它来画。
     *
     * 顺序：
     *   ① 皮肤站（LittleSkin 等，走 {@link SkinResolver}）—— 真正的皮肤来源
     *   ② 服务端 profile 缓存（在线账户解析过）
     *   ③ 纯离线（默认外观）
     *
     * ⚠️ 同账号冲突：如果解析出的 UUID 和当前在线玩家（比如你自己开着客户端）一样，
     *    直接用它会被服务端当重复登录踢掉。这时**保留皮肤、换回离线 UUID** ——
     *    反正客户端画皮肤只看 textures，不看 UUID。
     */
    private static GameProfile resolveProfile(MinecraftServer server, String name, UUID offlineUuid) {
        // ① 皮肤站
        try {
            var fetched = SkinResolver.resolve(name, offlineUuid).get(12, java.util.concurrent.TimeUnit.SECONDS);
            if (fetched.isPresent()) {
                GameProfile real = fetched.get();
                var clash = server.getPlayerList().getPlayer(real.getId());
                if (clash != null) {
                    GameProfile p = new GameProfile(offlineUuid, name);
                    copyProperties(real, p);
                    Log.info("皮肤：皮肤站命中，但 UUID 与在线的 " + clash.getGameProfile().getName()
                            + " 冲突 → 保留皮肤、改用离线 UUID");
                    return p;
                }
                Log.info("皮肤：皮肤站命中 " + real.getName() + " " + real.getId()
                        + " → " + SkinResolver.describeSkin(real));
                return real;
            }
        } catch (Throwable t) {
            Log.warn("皮肤站解析失败：" + t);
        }

        // ② 服务端 profile 缓存
        try {
            GameProfileCache.setUsesAuthentication(false);
            var cached = server.getProfileCache().get(name);
            GameProfileCache.setUsesAuthentication(server.isDedicatedServer() && server.usesAuthentication());
            if (cached.isPresent() && cached.get().getProperties().containsKey("textures")) {
                Log.info("皮肤：用服务端缓存 profile（" + name + "）");
                return cached.get();
            }
        } catch (Throwable t) {
            Log.warn("查 profile 缓存失败：" + t);
        }

        Log.info("皮肤：没有 textures，使用离线外观（可在 config/dshmc 里换皮肤站）");
        return new GameProfile(offlineUuid, name);
    }
    /** 把 properties（尤其是 textures）从一个 profile 拷到另一个 */
    private static void copyProperties(GameProfile from, GameProfile to) {
        for (var entry : from.getProperties().entries()) {
            to.getProperties().put(entry.getKey(), entry.getValue());
        }
    }

    /**
     * 离线 UUID（和 Java 版离线服一致）：
     * UUID.nameUUIDFromBytes("OfflinePlayer:" + name) 的 v3 变体。
     */
    public static UUID offlineUuid(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }

    /** 按名字找在线玩家（假玩家也在里面） */
    public static Optional<ServerPlayer> findOnline(MinecraftServer server, String name) {
        ServerPlayer p = server.getPlayerList().getPlayerByName(name);
        return Optional.ofNullable(p);
    }

    @Override
    public void tick() {
        super.tick();
        // 🔴 假玩家没有真实 netty 连接：真实玩家的 `Player.tick()`（→ aiStep，原版拾取、
        //    饥饿/回血、水下呼吸、药水效果计时）是由 `ServerGamePacketListenerImpl.tick()`
        //    → `ServerPlayer.doTick()` 驱动的，而假玩家的 connection 只是个壳子，永远不会被 tick。
        //    实测证据：`aiStep` 探针恒为 0，且拾取必须靠 `playerTouch` 兜底。
        //    真实玩家每 tick 都有这两步（实体 tick + 连接 tick），这里手动补上第二步。
        try {
            doTick();
        } catch (Throwable t) {
            com.dshmc.bridge.Log.warn("[假玩家] doTick 失败：" + t);
        }
        // 服务端玩家不会自己走，动作层每 tick 推一下
        try {
            tickNo++;
            // 每 2 秒报一次"tick 活着 / 有没有在走"——排查"决策选了但人不动"用
            if (tickNo % 40 == 0) {
                com.dshmc.bridge.Log.info("[假玩家tick] n=" + tickNo
                        + " walking=" + ServerActions.isWalking()
                        + " aiStep=" + aiStepCount
                        + " pos=" + (int) getX() + "," + (int) getY() + "," + (int) getZ());
            }
            // 死亡时不要继续走路点（尸体不该移动）；重生由 BrainRunner 负责
            if (!isDeadOrDying()) {
                if (com.dshmc.server.Riding.get().isBusy()) {
                    com.dshmc.server.Riding.get().tick(this);
                } else {
                    ServerActions.tick(this);
                }
                // 熔炼状态机每 10 tick 推一次（不依赖脑开关，指令也能完成）
                if (tickNo % 10 == 0) com.dshmc.brain.Smelt.get().tick(this);
        if (tickNo % 10 == 0) com.dshmc.server.HouseBuilder.get().tick(this);
        if (tickNo % 10 == 0) com.dshmc.server.Farmer.get().tick(this);
        if (tickNo % 10 == 0) com.dshmc.server.Miner.get().tick(this);
        if (tickNo % 10 == 0) com.dshmc.server.Shelter.get().tick(this);
        if (tickNo % 10 == 0) com.dshmc.server.Tidy.get().tick(this);
        if (tickNo % 10 == 0) com.dshmc.server.YardBuilder.get().tick(this);
        if (tickNo % 10 == 0) com.dshmc.server.HomeLight.get().tick(this);
        if (tickNo % 10 == 0) com.dshmc.server.BaseCamp.get().tick(this);
                // 每 3 tick（150ms）做一次前方墙面探针（用户方案：3×3×(2n+1) + 16 条 16 格射线）
                if (tickNo % 3 == 0) com.dshmc.server.WallProbe.get().tick(this);
            }
        } catch (Throwable t) {
            // 🔴 动作层异常绝不能把服务端带崩：停手并记日志
            com.dshmc.bridge.Log.warn("动作层异常，已停手：" + t);
            ServerActions.stop(this);
        }
    }

    /** 探针：`Player.aiStep()` 到底有没有被调用（原版拾取/回血都在里面） */
    public static long aiStepCount = 0;

    @Override
    public void aiStep() {
        aiStepCount++;
        super.aiStep();
    }

    private static long tickNo = 0;
}
