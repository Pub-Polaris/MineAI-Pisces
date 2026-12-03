package com.dshmc.swarm;

import com.dshmc.bridge.Log;
import com.dshmc.mlp.RawInputPolicy;
import com.dshmc.server.FakeClientConnection;
import com.mojang.authlib.GameProfile;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 蜂群里的一个服务端假玩家（多实例版）。
 *
 * 为什么不直接 {@code new FakePlayer}：{@code com.dshmc.server.FakePlayer} 是
 * **单例**（静态 {@code current}），它的动作层 {@code ServerActions} 也是静态状态机，
 * 只能驱动一个 Sakura。这里在同一套 {@code ServerPlayer + placeNewPlayer} 构造上
 * 重写一份**每实例独立**的状态（寻路/转向/跳跃/攻击冷却都在字段里），
 * 不改单 Sakura 的任何代码。
 *
 * 移动方式和 {@code ServerActions} 一致：服务端玩家
 * {@code isControlledByLocalInstance()==false} → 原版 {@code travel()} 不执行，
 * 所以每个 tick 用 {@link #move(MoverType, Vec3)} 手动推位置（碰撞/液体/台阶
 * 仍由原版处理）。底层输入由 {@link SwarmAgentBody} 每 1~2 秒决策一次。
 */
public final class SwarmPlayer extends ServerPlayer {

    /** 走路/冲刺/潜行每 tick 位移（与 ServerActions 的 STEP/SPRINT_STEP 同量级）。 */
    private static final double WALK_STEP = 0.22;
    private static final double SPRINT_STEP = 0.32;
    private static final double SNEAK_STEP = 0.09;
    /** 跳跃上升每 tick 的位移 / 起跳后持续 tick 数。 */
    private static final double JUMP_UP = 0.30;
    private static final int JUMP_TICKS = 4;
    /** 不在空中时下落速度（服务端玩家没有原版重力结算）。 */
    private static final double FALL_DOWN = -0.40;

    private SwarmAgentBody agent;
    private Vec3 home;

    /* -------- 底层输入（由 agent 每 1~2 秒写入） -------- */
    private boolean inForward, inBack, inLeft, inRight;
    private boolean inJump, inSprint, inSneak, inAttack, inUse;
    private int inHotbar = -1;

    /* -------- 每实例状态 -------- */
    private int jumpTicks;
    private int stuckTicks;
    private long nextAttackAt;
    private long nextUseAt;
    private long deathAt;
    private long invulnUntil;
    private long deaths;
    private long ticks;
    /** 最近一次真正移动/离地的时间；长时间卡住就强制传送到安全点。 */
    private long lastProgressAt;
    private long lastEscapeAt;
    /** 连续在深层（地表下 >8 格）的时间；超过 12s 拉回地表，避免 100 bot 钻进洞穴失踪。 */
    private long undergroundSince;

    private SwarmPlayer(MinecraftServer server, ServerLevel level, GameProfile profile,
                        ClientInformation clientInfo) {
        super(server, level, profile, clientInfo);
    }

    /* -------------------------------- 生成 -------------------------------- */

    /**
     * 造一个蜂群玩家并放进世界。
     *
     * @return 成功返回实例；失败抛异常（由 SwarmRuntime 计数/记录）
     */
    public static SwarmPlayer spawn(MinecraftServer server, ServerLevel level, String name,
                                    double x, double y, double z, float yaw) {
        UUID uuid = offlineUuid(name);
        GameProfile profile = new GameProfile(uuid, name);
        CommonListenerCookie cookie = CommonListenerCookie.createInitial(
                new GameProfile(UUID.randomUUID(), "dshmc-swarm"), false);

        SwarmPlayer p = new SwarmPlayer(server, level, profile, cookie.clientInformation());
        server.getPlayerList().placeNewPlayer(
                new FakeClientConnection(PacketFlow.SERVERBOUND), p, cookie);

        p.teleportTo(level, x, y, z, yaw, 0f);
        p.setHealth(p.getMaxHealth());
        p.unsetRemoved();
        p.entityData.set(DATA_PLAYER_MODE_CUSTOMISATION, (byte) 0x7f);
        p.home = new Vec3(x, y, z);
        p.lastProgressAt = System.currentTimeMillis();
        return p;
    }

    /** 离线 UUID（与 Java 离线服一致：OfflinePlayer:<name> 的 v3 变体）。 */
    public static UUID offlineUuid(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }

    /* -------------------------------- tick -------------------------------- */

    @Override
    public void tick() {
        super.tick();
        // 假连接永远不会被 netty tick；真实玩家的 doTick 由连接驱动，这里手动补
        try {
            doTick();
        } catch (Throwable t) {
            Log.warn("[swarm] doTick 失败：" + t);
        }
        if (isRemoved() || level() == null) return;

        ticks++;
        long now = System.currentTimeMillis();

        // 决策 + 指标节流（由 runtime 统管；死亡时 agent 自己不决策）
        try {
            SwarmRuntime.get().onPlayerTick(this);
        } catch (Throwable t) {
            Log.warn("[swarm] onPlayerTick 异常：" + t);
        }
        if (isRemoved()) return;

        if (invulnUntil > 0 && now >= invulnUntil) {
            invulnUntil = 0;
            setInvulnerable(false);
        }

        if (isDeadOrDying()) {
            respawnIfNeeded(now);
            return;
        }
        guardVoid();
        try {
            tickControl(now);
        } catch (Throwable t) {
            Log.warn("[swarm] 控制异常（已清零输入）：" + t);
            clearControl();
        }
    }

    /* ------------------------------ 移动控制 ------------------------------ */

    private void tickControl(long now) {
        // 吃东西/拉弓等 use 状态中不要移动，否则原版会取消使用
        if (isUsingItem()) {
            setSprinting(false);
            return;
        }

        double yawRad = Math.toRadians(getYRot());
        double fx = -Math.sin(yawRad);
        double fz = Math.cos(yawRad);
        double rx = -Math.cos(yawRad);
        double rz = -Math.sin(yawRad);

        double rawF = (inForward ? 1 : 0) - (inBack ? 1 : 0);
        double rawR = (inRight ? 1 : 0) - (inLeft ? 1 : 0);
        double dx = fx * rawF + rx * rawR;
        double dz = fz * rawF + rz * rawR;
        double len = Math.hypot(dx, dz);
        boolean moving = len > 1e-6;
        if (moving) {
            dx /= len;
            dz /= len;
        }

        setSprinting(inSprint && moving);
        setShiftKeyDown(inSneak);

        double step = inSneak ? SNEAK_STEP : (inSprint ? SPRINT_STEP : WALK_STEP);
        double my = 0;
        if (isInWater() || isInLava()) {
            my = moving ? 0.03 : 0.12;   // 上浮
            jumpTicks = 0;
        } else {
            if (inJump && onGround() && jumpTicks == 0) {
                jumpTicks = JUMP_TICKS;
            }
            if (jumpTicks > 0) {
                my = JUMP_UP;
                jumpTicks--;
            } else if (!onGround()) {
                my = FALL_DOWN;
            }
        }

        double beforeX = getX();
        double beforeZ = getZ();
        if (moving || my != 0) {
            move(MoverType.SELF, new Vec3(moving ? dx * step : 0, my, moving ? dz * step : 0));
        }

        // 卡住自救：先跳，连续卡住就随机转向（网格里 bot 会互相挤）
        if (moving) {
            double moved = Math.hypot(getX() - beforeX, getZ() - beforeZ);
            if (moved < 0.005) {
                stuckTicks++;
                if (stuckTicks == 6 && onGround()) jumpTicks = JUMP_TICKS;
                if (stuckTicks >= 18) {
                    stuckTicks = 0;
                    setYRot(getYRot() + (float) (ThreadLocalRandom.current().nextDouble() * 120 - 60));
                    setYHeadRot(getYRot());
                    inForward = false;
                    inBack = false;
                    inLeft = false;
                    inRight = false;
                }
                // 深坑/墙体不是跳一下就上得去的：4 秒没有水平进展就强制找安全点。
                if (now - lastProgressAt > 4000 && now - lastEscapeAt > 5000) {
                    escapeStuck(now);
                }
            } else {
                stuckTicks = 0;
                lastProgressAt = now;
            }
        } else {
            // 站着不动不算卡住；但别让上一个 lastProgressAt 过期后误触发
            lastProgressAt = now;
        }

        // 深层逗留太久：拉回同列地表（挖矿可以，但不许整群住进洞穴）。
        try {
            ServerLevel lv = (ServerLevel) level();
            int surface = lv.getHeight(
                    net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                    getBlockX(), getBlockZ());
            if (getY() < surface - 8) {
                if (undergroundSince == 0) undergroundSince = now;
                if (now - undergroundSince > 12_000 && now - lastEscapeAt > 15_000) {
                    net.minecraft.core.BlockPos surf = surfaceNear(lv, getBlockX(), getBlockZ());
                    if (surf != null) {
                        teleportTo(lv, surf.getX() + 0.5, surf.getY(), surf.getZ() + 0.5, getYRot(), 0f);
                        setDeltaMovement(Vec3.ZERO);
                        Log.info("[swarm] " + getGameProfile().getName() + " 深层停留过久 → 回地表 " + surf.toShortString());
                    }
                    undergroundSince = 0;
                    lastEscapeAt = now;
                }
            } else {
                undergroundSince = 0;
            }
        } catch (Throwable ignored) {
        }

        // 攻击（按武器冷却节流）
        if (inAttack && now >= nextAttackAt) {
            Entity target = nearestAttackable(3.5);
            if (target != null && getAttackStrengthScale(0.5f) >= 0.95f) {
                lookAtPoint(target.getX(), target.getEyeY(), target.getZ());
                attack(target);
                nextAttackAt = now + 650;
            } else {
                nextAttackAt = now + 200;
            }
        }
        // 使用/右键（节流）
        if (inUse && now >= nextUseAt) {
            try {
                gameMode.useItem(this, (ServerLevel) level(), getMainHandItem(), InteractionHand.MAIN_HAND);
            } catch (Throwable ignored) {
                // 使用失败不影响控制循环
            }
            nextUseAt = now + 500;
        }
        // 快捷栏切换
        if (inHotbar >= 0 && inHotbar <= 8 && getInventory().selected != inHotbar) {
            getInventory().selected = inHotbar;
        }
    }

    /** 深坑/被挤住：找 32 格内安全落点传送；找不到就回到当前列地表。 */
    private void escapeStuck(long now) {
        lastEscapeAt = now;
        lastProgressAt = now;
        try {
            ServerLevel lv = (ServerLevel) level();
            net.minecraft.core.BlockPos safe = com.dshmc.server.ServerActions.findSafeSpot(this, 32);
            if (safe == null) {
                safe = surfaceNear(lv, getBlockX(), getBlockZ());
            } else {
                // findSafeSpot 可能找到洞穴地面；优先回到同一列的地表，避免"换个坑继续卡"。
                net.minecraft.core.BlockPos upper = surfaceNear(lv, safe.getX(), safe.getZ());
                if (upper != null && upper.getY() > safe.getY() + 1) safe = upper;
            }
            if (safe == null) {
                int surface = lv.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, getBlockX(), getBlockZ());
                safe = new net.minecraft.core.BlockPos(getBlockX(), Math.max(surface + 1, lv.getMinBuildHeight() + 2), getBlockZ());
            }
            teleportTo(lv, safe.getX() + 0.5, safe.getY(), safe.getZ() + 0.5, getYRot(), 0f);
            setDeltaMovement(Vec3.ZERO);
            Log.info("[swarm] " + getGameProfile().getName() + " 卡住自救 → " + safe.toShortString());
        } catch (Throwable t) {
            Log.warn("[swarm] " + getGameProfile().getName() + " 卡住自救失败：" + t);
        }
    }

    /** 某列最高可站立点（优先地表，避免洞穴/坑底）。 */
    private static net.minecraft.core.BlockPos surfaceNear(ServerLevel lv, int x, int z) {
        int minY = lv.getMinBuildHeight() + 2;
        int top = Math.min(lv.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) + 2,
                lv.getMaxBuildHeight() - 2);
        for (int y = top; y >= Math.max(minY, top - 16); y--) {
            net.minecraft.core.BlockPos p = new net.minecraft.core.BlockPos(x, y, z);
            var f = lv.getBlockState(p);
            var h = lv.getBlockState(p.above());
            var b = lv.getBlockState(p.below());
            if (f.getCollisionShape(lv, p).isEmpty()
                    && h.getCollisionShape(lv, p.above()).isEmpty()
                    && !b.getCollisionShape(lv, p.below()).isEmpty()
                    && f.getFluidState().isEmpty()
                    && b.getFluidState().isEmpty()) {
                return p;
            }
        }
        return null;
    }

    private Entity nearestAttackable(double radius) {
        ServerLevel lv = (ServerLevel) level();
        AABB box = getBoundingBox().inflate(radius);
        List<Entity> list = lv.getEntities(this, box,
                e -> e.isAlive() && e != this && e instanceof LivingEntity && !(e instanceof Player));
        Entity best = null;
        double bestD = Double.MAX_VALUE;
        for (Entity e : list) {
            double d = e.distanceToSqr(this);
            if (d < bestD) {
                bestD = d;
                best = e;
            }
        }
        return best;
    }

    /* ------------------------------ 复活/保命 ------------------------------ */

    private void respawnIfNeeded(long now) {
        if (deathAt == 0) {
            deathAt = now;
            deaths++;
            Log.info("[swarm] " + getGameProfile().getName() + " 死亡（累计 " + deaths + "）");
            return;
        }
        if (now - deathAt < 1200) return;
        deathAt = 0;
        setHealth(getMaxHealth());
        getFoodData().setFoodLevel(20);
        getFoodData().setSaturation(5f);
        deathTime = 0;
        setPose(Pose.STANDING);
        clearFire();
        setDeltaMovement(0, 0, 0);
        invulnUntil = now + 3000;
        setInvulnerable(true);
        clearControl();
        if (home != null) {
            teleportTo((ServerLevel) level(), home.x, home.y, home.z, getYRot(), 0f);
        }
        setDeltaMovement(0, 0, 0);
        Log.info("[swarm] " + getGameProfile().getName() + " 复活 hp=" + getHealth());
    }

    private void guardVoid() {
        if (level() == null) return;
        if (getY() < ((ServerLevel) level()).getMinBuildHeight() - 8) {
            Vec3 safe = home != null ? home : new Vec3(getX(), 80, getZ());
            teleportTo((ServerLevel) level(), safe.x, safe.y + 1, safe.z, getYRot(), 0f);
            setDeltaMovement(0, 0, 0);
            Log.warn("[swarm] " + getGameProfile().getName() + " 掉出世界，拉回出生点");
        }
    }

    /* ------------------------------ 输入/转向 ------------------------------ */

    /** 把背包里第一个后缀匹配的物品放到当前热键槽（工具/武器用）；找不到返回 false。 */
    public boolean equipItemEnding(String suffix) {
        var inv = getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            var st = inv.getItem(i);
            if (st.isEmpty()) continue;
            String id = net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(st.getItem()).getPath();
            if (id.endsWith(suffix)) {
                inv.selected = i;
                return true;
            }
        }
        return false;
    }

    /** 写入一次决策的底层控制。 */
    public void setControl(RawInputPolicy.ControlState c) {
        if (c == null) {
            clearControl();
            return;
        }
        inForward = c.forward();
        inBack = c.back();
        inLeft = c.left();
        inRight = c.right();
        inJump = c.jump();
        inSprint = c.sprint();
        inSneak = c.sneak();
        inAttack = c.attack();
        inUse = c.use();
        inHotbar = c.hotbar();
        if (c.yawDelta() != 0f || c.pitchDelta() != 0f) {
            turn(c.yawDelta(), c.pitchDelta());
        }
    }

    public void clearControl() {
        inForward = inBack = inLeft = inRight = false;
        inJump = inSprint = inSneak = inAttack = inUse = false;
        inHotbar = -1;
        jumpTicks = 0;
        stuckTicks = 0;
    }

    /** 相对转向（度）。 */
    public void turn(float yawDelta, float pitchDelta) {
        setYRot(getYRot() + yawDelta);
        setYHeadRot(getYRot());
        setXRot(clamp(getXRot() + pitchDelta, -85f, 85f));
    }

    /** 绝对朝向（度）。 */
    public void faceYaw(float yaw) {
        setYRot(yaw);
        setYHeadRot(yaw);
    }

    /** 看向世界坐标（服务端玩家没有输入包，直接改朝向即可）。 */
    public void lookAtPoint(double tx, double ty, double tz) {
        Vec3 eye = getEyePosition();
        double dx = tx - eye.x;
        double dy = ty - eye.y;
        double dz = tz - eye.z;
        double horiz = Math.hypot(dx, dz);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.max(1e-6, horiz)));
        faceYaw(yaw);
        setXRot(clamp(pitch, -85f, 85f));
    }

    /** 朝一个水平方向（yaw）。 */
    public void faceToward(double x, double z) {
        double dx = x - getX();
        double dz = z - getZ();
        faceYaw((float) Math.toDegrees(Math.atan2(-dx, dz)));
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /* -------------------------------- 访问器 -------------------------------- */

    public SwarmAgentBody agent() {
        return agent;
    }

    void setAgent(SwarmAgentBody agent) {
        this.agent = agent;
    }

    public Vec3 home() {
        return home;
    }

    public long deaths() {
        return deaths;
    }

    public long ticks() {
        return ticks;
    }

    public boolean attackHeld() {
        return inAttack;
    }

    public boolean useHeld() {
        return inUse;
    }

    public boolean moveHeld() {
        return inForward || inBack || inLeft || inRight;
    }

    public int hotbar() {
        return inHotbar;
    }

    public void setHome(Vec3 home) {
        this.home = home;
    }

    /** 从服务器玩家列表移除（SwarmRuntime.stop 用）。 */
    public void despawn() {
        try {
            if (getServer() != null) {
                getServer().getPlayerList().remove(this);
            }
        } catch (Throwable t) {
            Log.warn("[swarm] 移除 " + getGameProfile().getName() + " 失败：" + t);
        }
    }
}
