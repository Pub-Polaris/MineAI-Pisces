package com.dshmc.bridge;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

/**
 * 客户端"视线采集器"（可选，`-Ddshmc.recordLook=true`）。
 *
 * 用途：让**真人**在游戏里正常走动几分钟，把每 2 tick 的 yaw/pitch/速度/冲刺状态落到
 * `%TEMP%\dshmc-look.jsonl`；`tools/look-stats.mjs` 统计出"真人走路时视线怎么动"的分布，
 * 再拿去调 `brain/Look.java` 的参数（现在是一组保守的默认值）。
 *
 * 只在客户端 tick 里调用（DshMcMod 是 Dist.CLIENT 订阅者），服务端不会加载这个类。
 */
public final class LookRecorder {

    private static final Path FILE = Paths.get(System.getProperty("java.io.tmpdir"), "dshmc-look.jsonl");
    private static long n = 0;
    private static boolean announced = false;

    private LookRecorder() {}

    /** 由客户端 tick 调用；每 2 tick 写一行 */
    public static void tick() {
        n++;
        if (n % 2 != 0) return;
        try {
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer p = mc.player;
            if (p == null) return;
            if (!announced) {
                announced = true;
                Log.info("[LOOK] 开始在 " + FILE + " 记录视线（真人采集用）");
            }
            double vx = p.getX() - p.xo;
            double vz = p.getZ() - p.zo;
            double speed = Math.sqrt(vx * vx + vz * vz) * 20.0; // 格/秒
            var o = new com.google.gson.JsonObject();
            o.addProperty("t", System.currentTimeMillis());
            o.addProperty("yaw", Math.round(p.getYRot() * 100) / 100.0);
            o.addProperty("pitch", Math.round(p.getXRot() * 100) / 100.0);
            o.addProperty("sprint", p.isSprinting());
            o.addProperty("moving", speed > 0.05);
            o.addProperty("onGround", p.onGround());
            o.addProperty("speed", Math.round(speed * 10) / 10.0);
            o.addProperty("item", p.getMainHandItem().isEmpty() ? "empty"
                    : net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(p.getMainHandItem().getItem()).getPath());
            Files.writeString(FILE, o + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Throwable ignored) {
            // 采集失败不能影响客户端
        }
    }
}
