package com.dshmc.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.dshmc.bridge.Log;
import net.neoforged.fml.loading.FMLPaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * 用户配置：<gameDir>/config/dshmc.json。
 *
 * 为什么要有它：以前所有参数都是 JVM 系统属性（-Ddshmc.xxx=...），
 * 改一个值要重开客户端、还得记得命令行怎么写。现在改成一份 json：
 *   · 游戏内 F9 界面能改（ConfigScreen）
 *   · 聊天栏 !set 也能改（ChatCommands）
 *   · 直接编辑文件也行
 *
 * 三条硬规矩：
 *   1. **不存任何凭据**。账户/令牌只在 DSH 侧，这个文件里永远没有密码。
 *   2. 读到坏文件**不覆盖用户文件**，改名成 .bad 再用默认值起。
 *   3. 任何数值都要钳到合法范围，坏配置不能把客户端搞崩。
 *
 * 优先级：JVM 系统属性 > dshmc.json > 内置默认值。
 * （保留系统属性是为了调试时不改文件就能试参数。）
 */
public final class UserConfig {

    /* ------------------------------------------------------------ 分组 --- */

    /** 桥接：mod 往哪里上报状态 */
    public static final class Bridge {
        /** 上报地址。DSH 插件在跑时是 localhost，也可以指向另一台机器 */
        public String url = "http://127.0.0.1:18765/dshmc/state";
        /** 上报间隔毫秒。200ms=5Hz；压太低会拖主线程 */
        public int intervalMs = 200;
    }

    /** 决策机（L0/L1/L2）—— 跑在客户端进程里，不依赖 DSH */
    public static final class Brain {
        /** 总开关。关掉她就只执行人工命令 */
        public boolean enabled = false;
        /**
         * 谁来驱动动作：
         *   "ingame" = 进程内决策机（推荐，关掉 DSH 也能玩）
         *   "dsh"    = 老行为，DSH 那边算好了发命令过来
         */
        public String owner = "ingame";
        /** 决策频率毫秒。默认 500ms=2Hz，比上报慢一档，够用又省 CPU */
        public int tickMs = 500;
        /** 连续失败几次就放弃当前目标（冷却期内不再选它） */
        public int failLimit = 6;
        /** 目标失败后的冷却毫秒 */
        public int failCooldownMs = 20000;
        /** 动机层（anchor / code / obsession）总开关 */
        public boolean motives = true;
    }

    /** 行为：影响"怎么做事"的参数 */
    public static final class Behavior {
        /** 找资源时的搜索半径（格） */
        public int digRadius = 24;
        /** 够得着的距离（格）。超过这个距离的方块不算目标 */
        public double reach = 4.5;
        /** 允许往下挖几格去够矿石（0=不许） */
        public int allowDigBelow = 2;
        /** 走路是否疾跑 */
        public boolean sprint = true;
        /** A3 目标承诺：同一个目标至少坚持多久（毫秒）才允许换 */
        public int minCommitMs = 4000;
        /** 死了自动重生（不重生会永远卡在死亡界面） */
        public boolean autoRespawn = true;
        /** 有怪贴脸自动反击 */
        public boolean selfDefense = true;
        /** 自言自语（干活时偶尔说一句） */
        public boolean narrate = true;
    }

    /** 调试 */
    public static final class Debug {
        /** 日志级别：quiet / normal / verbose */
        public String logLevel = "normal";
        /** 打印 A* 放弃的原因 */
        public boolean logGiveUp = true;
        /** 把每次决策打到日志（排查"她为什么不动"用） */
        public boolean dumpDecisions = false;
        /** 落策略语料（JSONL，见 docs/TRACE.md）；默认关 */
        public boolean trace = false;
        /** 客户端原始输入采集（raw-input JSONL，给 MLP 训练）；GUI 可开关，不必再加 -D */
        public boolean recordInput = false;
        /** 心跳（beat）间隔秒数 */
        public int traceBeatSec = 10;
    }

    /* ---------------------------------------------------------- 单例 --- */

    public final Bridge bridge = new Bridge();
    public final Brain brain = new Brain();
    public final Behavior behavior = new Behavior();
    public final Debug debug = new Debug();

    private static final UserConfig INSTANCE = new UserConfig();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private boolean loaded = false;
    private boolean loadFailed = false;
    private Path file = null;
    /** 防抖：改一次配置马上写盘会很吵，攒到 500ms 再写 */
    private long dirtyAt = 0;

    public static UserConfig get() {
        return INSTANCE;
    }

    private UserConfig() {}

    /* -------------------------------------------------------- 读 / 写 --- */

    private Path configPath() {
        if (file == null) {
            file = FMLPaths.CONFIGDIR.get().resolve("dshmc.json");
        }
        return file;
    }

    /** 幂等；构造函数和每次 tick 都可以安全调用 */
    public synchronized void load() {
        if (loaded) return;
        loaded = true;
        Path p = configPath();
        try {
            if (!Files.exists(p)) {
                Log.info("没有配置文件，用默认值：" + p);
                applySystemPropertyOverrides();
                saveNow();
                return;
            }
            String txt = Files.readString(p, StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(txt).getAsJsonObject();
            fromJson(o);
            sanitize();
            applySystemPropertyOverrides();
            Log.info("配置已加载：" + p);
        } catch (Throwable t) {
            // 🔴 坏文件绝不能覆盖。先留一份 .bad，再用默认值起 —— 用户还能自己捞回来。
            loadFailed = true;
            Log.warn("配置文件读不了（" + t + "），已保留为 dshmc.json.bad，本次用默认值");
            try {
                if (Files.exists(p)) {
                    Files.copy(p, p.resolveSibling("dshmc.json.bad"), StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Throwable ignored) {
            }
            applySystemPropertyOverrides();
            sanitize();
        }
    }

    private void fromJson(JsonObject o) {
        JsonObject b = obj(o, "bridge");
        if (b != null) {
            bridge.url = str(b, "url", bridge.url);
            bridge.intervalMs = num(b, "intervalMs", bridge.intervalMs);
        }
        JsonObject br = obj(o, "brain");
        if (br != null) {
            brain.enabled = bool(br, "enabled", brain.enabled);
            brain.owner = str(br, "owner", brain.owner);
            brain.tickMs = num(br, "tickMs", brain.tickMs);
            brain.failLimit = num(br, "failLimit", brain.failLimit);
            brain.failCooldownMs = num(br, "failCooldownMs", brain.failCooldownMs);
            brain.motives = bool(br, "motives", brain.motives);
        }
        JsonObject be = obj(o, "behavior");
        if (be != null) {
            behavior.digRadius = num(be, "digRadius", behavior.digRadius);
            behavior.reach = dbl(be, "reach", behavior.reach);
            behavior.allowDigBelow = num(be, "allowDigBelow", behavior.allowDigBelow);
            behavior.sprint = bool(be, "sprint", behavior.sprint);
        behavior.minCommitMs = num(be, "minCommitMs", behavior.minCommitMs);
            behavior.autoRespawn = bool(be, "autoRespawn", behavior.autoRespawn);
            behavior.selfDefense = bool(be, "selfDefense", behavior.selfDefense);
            behavior.narrate = bool(be, "narrate", behavior.narrate);
        }
        JsonObject d = obj(o, "debug");
        if (d != null) {
            debug.logLevel = str(d, "logLevel", debug.logLevel);
            debug.logGiveUp = bool(d, "logGiveUp", debug.logGiveUp);
            debug.dumpDecisions = bool(d, "dumpDecisions", debug.dumpDecisions);
            debug.trace = bool(d, "trace", debug.trace);
            debug.recordInput = bool(d, "recordInput", debug.recordInput);
            debug.traceBeatSec = num(d, "traceBeatSec", debug.traceBeatSec);
        }
    }

    public synchronized JsonObject toJson() {
        JsonObject o = new JsonObject();
        JsonObject b = new JsonObject();
        b.addProperty("url", bridge.url);
        b.addProperty("intervalMs", bridge.intervalMs);
        o.add("bridge", b);
        JsonObject br = new JsonObject();
        br.addProperty("enabled", brain.enabled);
        br.addProperty("owner", brain.owner);
        br.addProperty("tickMs", brain.tickMs);
        br.addProperty("failLimit", brain.failLimit);
        br.addProperty("failCooldownMs", brain.failCooldownMs);
        br.addProperty("motives", brain.motives);
        o.add("brain", br);
        JsonObject be = new JsonObject();
        be.addProperty("digRadius", behavior.digRadius);
        be.addProperty("reach", behavior.reach);
        be.addProperty("allowDigBelow", behavior.allowDigBelow);
        be.addProperty("sprint", behavior.sprint);
        be.addProperty("minCommitMs", behavior.minCommitMs);
        be.addProperty("autoRespawn", behavior.autoRespawn);
        be.addProperty("selfDefense", behavior.selfDefense);
        be.addProperty("narrate", behavior.narrate);
        o.add("behavior", be);
        JsonObject d = new JsonObject();
        d.addProperty("logLevel", debug.logLevel);
        d.addProperty("logGiveUp", debug.logGiveUp);
        d.addProperty("dumpDecisions", debug.dumpDecisions);
        d.addProperty("trace", debug.trace);
        d.addProperty("recordInput", debug.recordInput);
        d.addProperty("traceBeatSec", debug.traceBeatSec);
        o.add("debug", d);
        return o;
    }

    /** 标记有改动；由 tick 里的 flush() 统一落盘（防抖） */
    public synchronized void markDirty() {
        dirtyAt = System.currentTimeMillis();
    }

    /** tick 里调：改过且过了防抖窗口就写盘 */
    public synchronized void flush() {
        if (dirtyAt == 0) return;
        if (System.currentTimeMillis() - dirtyAt < 500) return;
        dirtyAt = 0;
        saveNow();
    }

    public synchronized void saveNow() {
        if (loadFailed) return; // 读到坏文件时不覆盖用户数据
        try {
            Path p = configPath();
            Files.createDirectories(p.getParent());
            Files.writeString(p, GSON.toJson(toJson()), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            Log.warn("配置写不进去：" + t);
        }
    }

    /* ------------------------------------------------------ 清洗 / 覆盖 --- */

    /** 把非法值钳回合法范围。坏配置不能让客户端崩 */
    private void sanitize() {
        bridge.intervalMs = clamp(bridge.intervalMs, 50, 5000);
        if (brain.owner == null) brain.owner = "ingame";
        if (!brain.owner.equals("ingame") && !brain.owner.equals("dsh")) brain.owner = "ingame";
        brain.tickMs = clamp(brain.tickMs, 100, 10000);
        brain.failLimit = clamp(brain.failLimit, 1, 100);
        brain.failCooldownMs = clamp(brain.failCooldownMs, 1000, 600000);
        behavior.digRadius = clamp(behavior.digRadius, 4, 48);
        if (behavior.reach < 2.0) behavior.reach = 2.0;
        if (behavior.reach > 6.0) behavior.reach = 6.0;
        behavior.allowDigBelow = clamp(behavior.allowDigBelow, 0, 8);
        behavior.minCommitMs = clamp(behavior.minCommitMs, 0, 60000);
        if (debug.logLevel == null) debug.logLevel = "normal";
        if (!debug.logLevel.equals("quiet") && !debug.logLevel.equals("normal")
                && !debug.logLevel.equals("verbose")) {
            debug.logLevel = "normal";
        }
    }

    /** 系统属性覆盖（调试用，优先级最高） */
    private void applySystemPropertyOverrides() {
        String v;
        if ((v = System.getProperty("dshmc.url")) != null) bridge.url = v;
        if ((v = System.getProperty("dshmc.intervalMs")) != null) bridge.intervalMs = parseInt(v, bridge.intervalMs);
        if ((v = System.getProperty("dshmc.brain")) != null) brain.enabled = Boolean.parseBoolean(v);
        if ((v = System.getProperty("dshmc.brainOwner")) != null) brain.owner = v;
        if ((v = System.getProperty("dshmc.tickMs")) != null) brain.tickMs = parseInt(v, brain.tickMs);
        if ((v = System.getProperty("dshmc.digRadius")) != null) behavior.digRadius = parseInt(v, behavior.digRadius);
        if ((v = System.getProperty("dshmc.logLevel")) != null) debug.logLevel = v;
        // 🔴 以前漏了这两项：启动器传了 -Ddshmc.dumpDecisions=true 却没人读，
        //    排查"她为什么不决策"时完全没有输出，白查很久。
        if ((v = System.getProperty("dshmc.dumpDecisions")) != null) debug.dumpDecisions = Boolean.parseBoolean(v);
        if ((v = System.getProperty("dshmc.logGiveUp")) != null) debug.logGiveUp = Boolean.parseBoolean(v);
    }

    /* ---------------------------------------------------------- 帮助 --- */

    private static int parseInt(String s, int dflt) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return dflt;
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : Math.min(v, hi);
    }

    private static JsonObject obj(JsonObject o, String k) {
        var e = o.get(k);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
    }

    private static String str(JsonObject o, String k, String dflt) {
        var e = o.get(k);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : dflt;
    }

    private static int num(JsonObject o, String k, int dflt) {
        var e = o.get(k);
        return e != null && e.isJsonPrimitive() ? e.getAsInt() : dflt;
    }

    private static double dbl(JsonObject o, String k, double dflt) {
        var e = o.get(k);
        return e != null && e.isJsonPrimitive() ? e.getAsDouble() : dflt;
    }

    private static boolean bool(JsonObject o, String k, boolean dflt) {
        var e = o.get(k);
        return e != null && e.isJsonPrimitive() ? e.getAsBoolean() : dflt;
    }
}
