package com.dshmc.bridge;

import java.util.ArrayDeque;
import java.util.Iterator;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientChatReceivedEvent;

/**
 * 客户端聊天钩子 —— 让她能“听到”游戏里说的话。
 *
 * 🔴 为什么不能用 ServerChatEvent：那个只有**我们自己的内置服务端**才会触发。
 *    连真实专用服（MCS）时服务端跑的是原版 jar，我们的 mod 不在那儿，
 *    所以玩家打的字根本到不了我们手上。必须在**客户端**接聊天包。
 *
 * 收到的内容会随状态一并发给 DSH（见 StateProvider 的 chat 字段）。
 */
@EventBusSubscriber(modid = DshMcMod.MODID, value = Dist.CLIENT)
public final class ChatHook {

    private ChatHook() {}

    /** 最多留多少条，够 LLM 看上下文就行 */
    private static final int MAX_LINES = 40;

    /** 每条 = {文本, 毫秒时间戳}；客户端主线程读写，加锁只为保险 */
    private static final ArrayDeque<String[]> LINES = new ArrayDeque<>();

    @SubscribeEvent
    public static void onChat(ClientChatReceivedEvent event) {
        try {
            if (event.getMessage() == null) return;
            String text = event.getMessage().getString();
            if (text == null) return;
            text = text.trim();
            if (text.isEmpty()) return;

            synchronized (LINES) {
                LINES.addLast(new String[]{text, String.valueOf(System.currentTimeMillis())});
                while (LINES.size() > MAX_LINES) LINES.removeFirst();
            }
            Log.info("听到聊天: " + text);
        } catch (Throwable ignored) {
            // 聊天钩子绝对不能把游戏搞崩
        }
    }

    /**
     * 取最近一段时间的聊天。
     *
     * @param sinceMs 只要比这个时间戳新的（毫秒）；传 0 表示全要
     */
    public static JsonArray recent(long sinceMs) {
        JsonArray out = new JsonArray();
        synchronized (LINES) {
            Iterator<String[]> it = LINES.iterator();
            while (it.hasNext()) {
                String[] line = it.next();
                long at;
                try {
                    at = Long.parseLong(line[1]);
                } catch (NumberFormatException e) {
                    continue;
                }
                if (at < sinceMs) continue;
                JsonObject o = new JsonObject();
                o.addProperty("text", line[0]);
                o.addProperty("at", at);
                out.add(o);
            }
        }
        return out;
    }
}
