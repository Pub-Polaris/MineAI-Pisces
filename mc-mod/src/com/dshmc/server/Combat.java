package com.dshmc.server;

import com.dshmc.bridge.Log;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;

/**
 * 战斗：按武器性质（伤害/冷却）灵活攻击。
 *
 * 为什么单独一个类：以前 ATTACK 每 500ms 拍一下，攻击冷却根本没好（剑 1.6 攻速，约 0.62s 才满），
 * 每次只打出 ~20% 伤害，还会压低击退/横扫。人类是"等冷却好了再砍"，这里把这件事做对。
 *
 * 武器优先级（只看原版，附魔/属性不追）：
 *   剑（铁>石>木）> 斧（铁>石>木）> 空手
 *   剑 DPS/横扫更好；斧单下伤害高但慢，只有在没剑时用。
 */
public final class Combat {

    private Combat() {}

    /** 剑/斧优先级表（从上到下） */
    private static final String[] SWORDS = {"netherite_sword", "diamond_sword", "iron_sword",
            "stone_sword", "wooden_sword", "golden_sword"};
    private static final String[] AXES = {"netherite_axe", "diamond_axe", "iron_axe",
            "stone_axe", "wooden_axe", "golden_axe"};

    /** 攻击冷却是否已满（人类会等到这一下打满伤害） */
    public static boolean ready(ServerPlayer p) {
        if (p == null) return false;
        return p.getAttackStrengthScale(0.5f) >= 0.85f;
    }

    /** 冷却进度 0~1（监控/自检用） */
    public static float progress(ServerPlayer p) {
        return p == null ? 0f : p.getAttackStrengthScale(0.5f);
    }

    /** 拿最好的武器（有剑用剑；没剑用斧；都没有就空手） */
    public static String bestWeapon(ServerPlayer p) {
        if (p == null) return null;
        for (String id : SWORDS) {
            if (ServerInteract.countItemBare(p, id) > 0) return id;
        }
        for (String id : AXES) {
            if (ServerInteract.countItemBare(p, id) > 0) return id;
        }
        return null;
    }

    /** 把最好的武器拿在手上；返回手上武器的 id（空手返回 null） */
    public static String equipBest(ServerPlayer p) {
        if (p == null) return null;
        String best = bestWeapon(p);
        if (best == null) return null;
        ItemStack hand = p.getMainHandItem();
        String held = net.minecraft.core.registries.BuiltInRegistries.ITEM
                .getKey(hand.getItem()).getPath();
        if (!hand.isEmpty() && best.equals(held)) return best;
        ServerInteract.holdBlock(p, best);
        return best;
    }

    /**
     * 按冷却攻击：冷却没好就返回 "wait"（调用方继续等，不算失败）。
     * @return 1=已攻击，0=在等冷却，-1=目标无效/攻击异常
     */
    public static int attackPaced(ServerPlayer p, Entity target) {
        if (target == null || !target.isAlive()) return -1;
        equipBest(p);
        if (!ready(p)) return 0;
        try {
            p.lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.EYES,
                    target.position());
            ServerActions.holdLook(p, p.getYRot(), p.getXRot(), 400);
            p.attack(target);
            return 1;
        } catch (Throwable t) {
            Log.warn("攻击失败：" + t);
            return -1;
        }
    }

    /** 目标是不是"值得等冷却再打"的活物 */
    public static boolean isLiving(Entity e) {
        return e instanceof LivingEntity le && le.isAlive() && le.getHealth() > 0;
    }

    /* ------------------------- 苦力怕：按膨胀状态判断 ------------------------- */

    /**
     * 苦力怕危险判据（源码：SwellGoal + Creeper.tick）。
     * - 距离² < 9（3 格）会开始膨胀；
     * - 膨胀开始后，只有距离² > 49（7 格）或失去视线才 setSwellDir(-1)，膨胀值才会每 tick -1；
     * - 因此"退 2 格"完全没用，必须离开 >7 格（这里留到 10 格更稳）。
     */
    public static boolean creeperDanger(int swellDir, double distSqr) {
        return distSqr <= 64.0 || (swellDir > 0 && distSqr <= 100.0);
    }

    /* ------------------------- 走位：冷却没好时后撤等 ------------------------- */

    /**
     * 纯判据（可离线单测）：冷却没好 + 近战怪贴脸 → 后撤等冷却。
     * 骷髅（远程）不后撤（应该贴上去）；苦力怕由调用方先撤（爆炸）。
     */
    public static boolean shouldKite(float progress, double distSqr, boolean meleeHostile) {
        return progress < 0.85f && distSqr <= 6.76 && meleeHostile;
    }

    public static boolean shouldKite(ServerPlayer p, Entity target) {
        if (p == null || target == null) return false;
        if (!(target instanceof net.minecraft.world.entity.monster.Monster)) return false;
        if (target instanceof net.minecraft.world.entity.monster.Skeleton) return false;
        if (target instanceof net.minecraft.world.entity.monster.Creeper) return false;
        return shouldKite(progress(p), target.distanceToSqr(p), true);
    }

    /** 往后撤 2 格（不给目标白嫖血量）；成功走起来返回 true */
    public static boolean retreatStep(ServerPlayer p, Entity target) {
        if (p == null || target == null) return false;
        try {
            double dx = p.getX() - target.getX();
            double dz = p.getZ() - target.getZ();
            double len = Math.hypot(dx, dz);
            if (len < 0.05) return false;
            int x = (int) Math.round(p.getX() + dx / len * 2.0);
            int z = (int) Math.round(p.getZ() + dz / len * 2.0);
            return ServerActions.walkTo(p, x, p.blockPosition().getY(), z, 48);
        } catch (Throwable t) {
            return false;
        }
    }
}
