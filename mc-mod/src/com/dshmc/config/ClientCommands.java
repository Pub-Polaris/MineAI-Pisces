package com.dshmc.config;

import com.dshmc.bridge.DshMcMod;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;

/**
 * 客户端指令（只在你自己的客户端上执行，不发到服务器）。
 *
 * `/dshmcgui` —— 打开配置界面。
 *
 * 为什么需要它：F9 是给手按的；但**自动化验证**（以及以后从 DSH 远程调）都需要一个
 * 能用指令触发的入口。客户端指令正好满足：单人、多人、有没有 op 都能用。
 */
@EventBusSubscriber(modid = DshMcMod.MODID, value = Dist.CLIENT)
public final class ClientCommands {

    private ClientCommands() {}

    @SubscribeEvent
    public static void onRegister(RegisterClientCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("dshmcgui")
                .executes(ctx -> {
                    Minecraft mc = Minecraft.getInstance();
                    mc.execute(() -> mc.setScreen(new ConfigScreen(mc.screen)));
                    ctx.getSource().sendSuccess(() -> Component.literal("§a已打开 DS HMC 配置"), false);
                    return 1;
                }));
    }
}
