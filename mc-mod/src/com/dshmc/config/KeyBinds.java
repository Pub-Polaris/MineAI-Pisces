package com.dshmc.config;

import com.mojang.blaze3d.platform.InputConstants;
import com.dshmc.bridge.DshMcMod;
import net.minecraft.client.KeyMapping;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import org.lwjgl.glfw.GLFW;

/**
 * 键位注册。
 *
 * 只绑一个键：**F9 打开配置界面**。原版 F9 没占用（F1-F8 是视角/截图那套，F11 全屏），
 * 而且玩家可以在「选项 → 控制 → 按键绑定」里自己改。
 *
 * 为什么这个类要单独存在：NeoForge 要求键位在 MOD 总线上注册
 * （{@code RegisterKeyMappingsEvent}），而每 tick 的点击检测在游戏总线上 ——
 * 两件事生命周期不同，混在一起容易在构造期就碰 Minecraft 单例。
 */
@EventBusSubscriber(modid = DshMcMod.MODID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.MOD)
public final class KeyBinds {

    /** 打开配置界面（默认 F9） */
    public static final KeyMapping OPEN_CONFIG = new KeyMapping(
            "key.dshmc.open_config",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F9,
            "key.categories.dshmc");

    private KeyBinds() {}

    @SubscribeEvent
    public static void onRegister(RegisterKeyMappingsEvent e) {
        e.register(OPEN_CONFIG);
    }
}
