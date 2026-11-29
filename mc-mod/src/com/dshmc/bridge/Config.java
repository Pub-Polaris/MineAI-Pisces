package com.dshmc.bridge;

import com.dshmc.config.UserConfig;

/**
 * 桥的配置。
 *
 * 以前这里是一堆 `static final` 常量 + JVM 系统属性；现在统一走
 * {@link UserConfig}（`config/dshmc.json`，游戏内 F9 可改）。
 *
 * 为什么改成方法而不是常量：配置现在**运行时可改**。
 * 常量在类初始化那一刻就定死了，改完必须重启客户端 —— 那就失去了"游戏内配置"的意义。
 * 这些方法每次调用都读最新值，开销就是一次字段读取，可以忽略。
 *
 * 注意 VERSION 还是常量：那是构建期事实，不是用户配置。
 */
public final class Config {

    public static final String VERSION = "0.44.0";

    /** DSH 插件接收状态的地址（可改：指向另一台机器也行） */
    public static String url() {
        return UserConfig.get().bridge.url;
    }

    /** 上报间隔 ms。默认 200ms = 5Hz */
    public static int intervalMs() {
        return UserConfig.get().bridge.intervalMs;
    }

/**
     * 🔴 客户端半边总开关。
     *
     * 那套"观察 + 驱动本地玩家"的机制是给**有客户端的机器人**用的。
     * 现在假玩家在服务端，客户端半边对你自己的游戏毫无用处，却还在满负荷跑：
     *   · 每 200ms 扫 17x9x17 = 2601 个方块（渲染线程，约 13000 次/秒）
     *   · 每 tick 跑 CommandExecutor 的十个子系统
     *   · 每 200ms 序列化整个背包 + 46 格菜单并发 HTTP
     * 这就是你自己的客户端被卡住的原因。
     *
     * 默认 **false**：不设这个开关就不做事（PCL 客户端天然休眠）。
     * 我们的启动器 tools/launch-client.mjs 会显式加 -Ddshmc.clientBot=true。
     */
    public static final boolean CLIENT_BOT = Boolean.parseBoolean(System.getProperty("dshmc.clientBot", "false"));

    /**
     * 🔴 整个 mod 的总开关：装上了但**什么都不做**。
     *
     * 为什么需要它：CLIENT_BOT 只挡住了客户端半边。但单人世界里 mod 的**服务端半边
     * 和你自己的客户端跑在同一个线程上** —— 启动 HTTP 桥、每 10 tick 构建状态、
     * 拦截聊天、假玩家每 tick 都要 tick……这些以前全部无条件运行。
     * 表现就是玩家按键要按住一两秒才响应（每帧被服务端逻辑吃掉）。
     *
     * 现在：CLIENT_BOT 或 autoSpawn 任一为真才算"这个进程是给机器人用的"，
     * 否则整个 mod 进入休眠 —— 只有 /dshmc 指令还注册着（不会自动做任何事）。
     *
     * 你的 PCL 客户端两个参数都没有 → mod 完全惰性。
     */
    public static final boolean ACTIVE =
            CLIENT_BOT || Boolean.parseBoolean(System.getProperty("dshmc.autoSpawn", "false"));

    /** 上报间隔：默认 500ms（原来是 200ms，5Hz 太密） */
    public static int postIntervalMs() {
        return Math.max(250, intervalMs());
    }

    private Config() {}
}
