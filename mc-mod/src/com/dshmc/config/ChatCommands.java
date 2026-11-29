package com.dshmc.config;

import com.dshmc.bridge.Log;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 游戏内配置指令（聊天栏 `!` 前缀）。
 *
 * 为什么单独一个类：这些指令**不需要 DSH 在跑**，也**不需要打开 F9 界面**，
 * 在聊天栏敲一行就生效。对"改个参数"这种小事，比开界面快得多。
 *
 * 支持的写法：
 *   !config show                      把当前配置分段打出来
 *   !set behavior.digRadius 32        改一项（带范围校验，非法值会被钳住并提示）
 *   !brain on | off                   开关决策机
 *   !owner ingame | dsh               切换谁来驱动动作
 *
 * 回复不在解析线程直接发（聊天事件不在客户端主线程），
 * 统一排队，由客户端 tick 里 {@link #flushReplies} 发出去。
 */
public final class ChatCommands {

    /** 待显示的回复（客户端 tick 消费） */
    private static final Queue<String> REPLIES = new ConcurrentLinkedQueue<>();

    private ChatCommands() {}

    /** 客户端 tick 里调：把排队的回复刷到聊天栏 */
    public static void flushReplies(Minecraft mc) {
        if (REPLIES.isEmpty()) return;
        if (mc == null || mc.player == null) return;
        String line;
        while ((line = REPLIES.poll()) != null) {
            mc.player.displayClientMessage(Component.literal(line), false);
        }
    }

    private static void reply(String s) {
        REPLIES.add(s);
    }

    /**
     * 尝试把一行 `!xxx` 当配置指令处理。
     * @return true = 已处理（不要再当成任务塞进队列）
     */
    public static boolean handle(String body) {
        String t = body == null ? "" : body.trim();
        if (t.isEmpty()) return false;
        String[] parts = t.split("\\s+");
        String cmd = parts[0].toLowerCase(Locale.ROOT);

        try {
            switch (cmd) {
                case "config": {
                    if (parts.length >= 2 && parts[1].equalsIgnoreCase("show")) {
                        showAll();
                        return true;
                    }
                    reply("§e用法：!config show");
                    return true;
                }
                case "set": {
                    if (parts.length < 3) {
                        reply("§e用法：!set <组>.<键> <值>　例：!set behavior.digRadius 32");
                        return true;
                    }
                    setValue(parts[1], parts[2]);
                    return true;
                }
                case "brain": {
                    String v = parts.length >= 2 ? parts[1].toLowerCase(Locale.ROOT) : "";
                    if (!v.equals("on") && !v.equals("off")) {
                        reply("§e用法：!brain on / !brain off");
                        return true;
                    }
                    boolean on = v.equals("on");
                    UserConfig.get().brain.enabled = on;
                    UserConfig.get().markDirty();
                    reply("§a决策机已" + (on ? "开启" : "关闭")
                            + "（owner=" + UserConfig.get().brain.owner + "）");
                    return true;
                }
                case "owner": {
                    String v = parts.length >= 2 ? parts[1].toLowerCase(Locale.ROOT) : "";
                    if (!v.equals("ingame") && !v.equals("dsh")) {
                        reply("§e用法：!owner ingame / !owner dsh");
                        return true;
                    }
                    UserConfig.get().brain.owner = v;
                    UserConfig.get().markDirty();
                    reply("§a动作驱动方 = " + v + (v.equals("ingame") ? "（关掉 DSH 也能玩）" : "（老行为）"));
                    return true;
                }
                default:
                    return false; // 不是配置指令 -> 交回原任务通道
            }
        } catch (Throwable e) {
            reply("§c指令出错：" + e.getMessage());
            Log.warn("配置指令出错：" + e);
            return true;
        }
    }

    private static void showAll() {
        UserConfig c = UserConfig.get();
        reply("§6===== DS HMC 配置 =====");
        reply("§7bridge.url §f" + c.bridge.url);
        reply("§7bridge.intervalMs §f" + c.bridge.intervalMs);
        reply("§7brain.enabled §f" + c.brain.enabled + "  §7owner §f" + c.brain.owner
                + "  §7tickMs §f" + c.brain.tickMs);
        reply("§7brain.failLimit §f" + c.brain.failLimit + "  §7failCooldownMs §f" + c.brain.failCooldownMs);
        reply("§7behavior.digRadius §f" + c.behavior.digRadius + "  §7reach §f" + c.behavior.reach
                + "  §7allowDigBelow §f" + c.behavior.allowDigBelow);
        reply("§7behavior.sprint §f" + c.behavior.sprint + "  §7autoRespawn §f" + c.behavior.autoRespawn
                + "  §7selfDefense §f" + c.behavior.selfDefense + "  §7narrate §f" + c.behavior.narrate);
        reply("§7debug.logLevel §f" + c.debug.logLevel + "  §7logGiveUp §f" + c.debug.logGiveUp
                + "  §7dumpDecisions §f" + c.debug.dumpDecisions);
        reply("§8改一项：!set <组>.<键> <值>");
    }

    /** 改一项并立即生效（写盘是防抖的） */
    private static void setValue(String path, String raw) {
        UserConfig c = UserConfig.get();
        String p = path.toLowerCase(Locale.ROOT);
        switch (p) {
            case "bridge.url" -> c.bridge.url = raw;
            case "bridge.intervalms" -> c.bridge.intervalMs = clampInt(raw, 50, 5000, c.bridge.intervalMs);
            case "brain.enabled" -> c.brain.enabled = parseBool(raw, c.brain.enabled);
            case "brain.owner" -> {
                String v = raw.toLowerCase(Locale.ROOT);
                if (!v.equals("ingame") && !v.equals("dsh")) {
                    reply("§c只能是 ingame 或 dsh");
                    return;
                }
                c.brain.owner = v;
            }
            case "brain.tickms" -> c.brain.tickMs = clampInt(raw, 100, 10000, c.brain.tickMs);
            case "brain.faillimit" -> c.brain.failLimit = clampInt(raw, 1, 100, c.brain.failLimit);
            case "brain.failcooldownms" -> c.brain.failCooldownMs =
                    clampInt(raw, 1000, 600000, c.brain.failCooldownMs);
            case "behavior.digradius" -> c.behavior.digRadius = clampInt(raw, 4, 48, c.behavior.digRadius);
            case "behavior.reach" -> {
                try {
                    double v = Double.parseDouble(raw);
                    c.behavior.reach = Math.max(2.0, Math.min(6.0, v));
                } catch (Throwable e) {
                    reply("§c不是数字：" + raw);
                    return;
                }
            }
            case "behavior.allowdigbelow" -> c.behavior.allowDigBelow =
                    clampInt(raw, 0, 8, c.behavior.allowDigBelow);
            case "behavior.sprint" -> c.behavior.sprint = parseBool(raw, c.behavior.sprint);
            case "behavior.autorespawn" -> c.behavior.autoRespawn = parseBool(raw, c.behavior.autoRespawn);
            case "behavior.selfdefense" -> c.behavior.selfDefense = parseBool(raw, c.behavior.selfDefense);
            case "behavior.narrate" -> c.behavior.narrate = parseBool(raw, c.behavior.narrate);
            case "debug.loglevel" -> c.debug.logLevel = raw.toLowerCase(Locale.ROOT);
            case "debug.loggiveup" -> c.debug.logGiveUp = parseBool(raw, c.debug.logGiveUp);
            case "debug.dumpdecisions" -> c.debug.dumpDecisions = parseBool(raw, c.debug.dumpDecisions);
            default -> {
                reply("§c没有这个配置项：" + path);
                return;
            }
        }
        c.markDirty();
        reply("§a已设置 " + path + " = " + raw);
    }

    private static int clampInt(String raw, int lo, int hi, int dflt) {
        try {
            int v = Integer.parseInt(raw.trim());
            return v < lo ? lo : Math.min(v, hi);
        } catch (Throwable e) {
            reply("§c不是数字：" + raw + "，保持 " + dflt);
            return dflt;
        }
    }

    private static boolean parseBool(String raw, boolean dflt) {
        String v = raw.toLowerCase(Locale.ROOT);
        if (v.equals("true") || v.equals("on") || v.equals("1") || v.equals("yes")) return true;
        if (v.equals("false") || v.equals("off") || v.equals("0") || v.equals("no")) return false;
        reply("§c不是开关值：" + raw + "，保持 " + dflt);
        return dflt;
    }
}
