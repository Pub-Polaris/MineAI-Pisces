package com.dshmc.server;

import net.minecraft.server.level.ServerPlayer;

/**
 * 长跑监控用的一行摘要：血量/饱食/坐标/home/策略/关键物品。
 *
 * 为什么单独一个类：`/dshmc stats` 要在服务器控制台/RCON 里一眼看到"她现在什么状态"，
 * 不依赖客户端 GUI，也不改变任何世界状态。
 */
public final class Stats {

    private Stats() {}

    public static String summary(ServerPlayer p) {
        if (p == null) return "无假玩家";
        StringBuilder sb = new StringBuilder();
        sb.append("hp=").append(String.format("%.1f", p.getHealth()));
        sb.append(" food=").append(p.getFoodData().getFoodLevel());
        sb.append(" pos=").append(p.getBlockX()).append(',')
                .append(p.getBlockY()).append(',').append(p.getBlockZ());
        var home = com.dshmc.brain.MotiveStore.get().homeAnchor();
        sb.append(" home=").append(home == null ? "none"
                : home.x() + "," + home.y() + "," + home.z());
        sb.append(" policy=").append(PolicyRuntime.get().isEnabled() ? "on" : "off");
        sb.append(" sword=").append(ServerInteract.countItemBare(p, "stone_sword")
                + ServerInteract.countItemBare(p, "iron_sword")
                + ServerInteract.countItemBare(p, "wooden_sword"));
        sb.append(" torch=").append(ServerInteract.countItemBare(p, "torch"));
        sb.append(" cobble=").append(ServerInteract.countItemBare(p, "cobblestone"));
        sb.append(" log=").append(ServerInteract.countItemBare(p, "oak_log"));
        sb.append(" shelter=").append(Shelter.get().isBusy() ? "busy" : "idle");
        sb.append(" light=").append(HomeLight.get().isBusy() ? "busy" : "idle");
        return sb.toString();
    }
}
