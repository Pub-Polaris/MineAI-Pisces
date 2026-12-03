package com.dshmc.bridge;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientTickEvent;

/**
 * DSH Minecraft Bridge —— 跑在真实客户端里的桥。
 *
 * 为什么要有它：mineflayer 是原版协议客户端，看不懂 mod 服务端的自定义封包，
 * 也点不了服务器弹的自定义 GUI。这个 mod 跑在客户端里，看到的就是玩家看到的世界。
 *
 * 通信方向：mod **主动连出去**（ws://127.0.0.1:18765），DSH 插件当服务端。
 * 这样 MC 开早开晚都行，mod 会自己重连；DSH 重启它也会连回来。
 */
@Mod(DshMcMod.MODID)
public class DshMcMod {
    public static final String MODID = "dshmc";

    public DshMcMod() {
        // 先加载配置，再启动桥 —— 桥要读配置里的地址和间隔
        com.dshmc.config.UserConfig.get().load();
        BridgeClient.get().start();
    }
}

/** 客户端 tick 钩子：所有碰 Minecraft 状态的操作都必须在主线程做。 */
@EventBusSubscriber(modid = DshMcMod.MODID, value = Dist.CLIENT)
class TickHook {
    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        BridgeClient.get().tick();
        // 可选：真人视线采集（-Ddshmc.recordLook=true），给 brain/Look 调参用
        if (Boolean.getBoolean("dshmc.recordLook")) {
            LookRecorder.tick();
        }
        // 可选：原始输入采集（-Ddshmc.recordInput=true），给离线 MLP 训练用；
        // 见 com.dshmc.input.InputRecorder（输出 <gameDir>/dshmc/raw-input/<world>/*.jsonl）
        if (com.dshmc.input.InputRecorder.enabled()) {
            com.dshmc.input.InputRecorder.tick();
        }
        // 配置改动是防抖落盘的，得有人定期 flush
        com.dshmc.config.UserConfig.get().flush();
        // 聊天栏指令的回复要在主线程发
        com.dshmc.config.ChatCommands.flushReplies(net.minecraft.client.Minecraft.getInstance());
        // F9：打开配置界面（键位可在「选项→控制」里改）
        var mc = net.minecraft.client.Minecraft.getInstance();
        if (mc != null && mc.player != null) {
            while (com.dshmc.config.KeyBinds.OPEN_CONFIG.consumeClick()) {
                mc.setScreen(new com.dshmc.config.ConfigScreen(mc.screen));
            }
        }
    }
}
