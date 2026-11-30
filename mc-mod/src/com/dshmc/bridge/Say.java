package com.dshmc.bridge;

import com.dshmc.brain.Decide;
import com.dshmc.brain.LLMProtocol;
import com.dshmc.brain.LLMProviders;
import com.dshmc.brain.Memory;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.fml.loading.FMLPaths;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * 陪伴第三课：让她偶尔说一句话。
 *
 * 设计：
 *   · 供应商预设（LLMProviders）+ 双协议（Chat Completions / Responses），HTTP 走 java.net.http；
 *   · 配置在服务器目录 `<gameDir>/dshmc/llm.json`（不进仓库；key 可用环境变量 DSHMC_LLM_KEY 兜底）；
 *   · **异步**：调用在单线程 daemon 里，拿到回复后 `server.execute` 回主线程 say，不阻塞 tick；
 *   · 冷却/每分钟上限/去重；失败只记状态码，不 fallback、不重试风暴；
 *   · key 永远不进日志（状态只显示 set/unset）。
 */
public final class Say {

    private Say() {}

    private static final Say INSTANCE = new Say();

    public static Say get() {
        return INSTANCE;
    }

    public record Config(boolean enabled, String provider, String model, String apiKey,
                         String protocol, String baseUrl, int timeoutMs, int cooldownSec,
                         int maxChars, int maxPerMinute, Map<String, String> extraHeaders) {
        static Config disabled() {
            return new Config(false, "deepseek", "deepseek-v4-flash", "", "auto", "",
                    8000, 90, 28, 2, Map.of());
        }
    }

    private final Object lock = new Object();
    private Config cfg = Config.disabled();
    private long cfgMtime = -1;
    private Path cfgPath = null;
    private long lastAt = 0;
    private String lastLine = null;
    private String lastError = null;
    private final Deque<String> recentLines = new ArrayDeque<>();
    private final Deque<Long> sentTimes = new ArrayDeque<>();
    private ExecutorService io = null;

    /* 测试钩子（不联网） */
    private Boolean testEnabled = null;
    private Integer testCooldown = null;
    private LLMProtocol.Style testStyle = null;
    private Function<String, String> testTransport = null;

    /* ---------------------------------------------------------- 配置读写 --- */

    private static Path file() {
        return FMLPaths.GAMEDIR.get().resolve("dshmc").resolve("llm.json");
    }

    public void reload() {
        synchronized (lock) {
            cfgPath = file();
            try {
                if (!Files.exists(cfgPath)) {
                    cfg = Config.disabled();
                    cfgMtime = -1;
                    return;
                }
                long m = Files.getLastModifiedTime(cfgPath).toMillis();
                cfgMtime = m;
                JsonObject o = JsonParser.parseString(Files.readString(cfgPath,
                        StandardCharsets.UTF_8)).getAsJsonObject();
                String key = str(o, "apiKey", "");
                if (key.isBlank()) {
                    String env = System.getenv("DSHMC_LLM_KEY");
                    if (env != null) key = env;
                }
                Map<String, String> headers = new LinkedHashMap<>();
                if (o.has("extraHeaders") && o.get("extraHeaders").isJsonObject()) {
                    for (var e : o.getAsJsonObject("extraHeaders").entrySet()) {
                        headers.put(e.getKey(), e.getValue().getAsString());
                    }
                }
                cfg = new Config(
                        bool(o, "enabled", false),
                        str(o, "provider", "deepseek"),
                        str(o, "model", "deepseek-v4-flash"),
                        key,
                        str(o, "protocol", "auto"),
                        str(o, "baseUrl", ""),
                        num(o, "timeoutMs", 8000),
                        num(o, "cooldownSec", 90),
                        num(o, "maxChars", 28),
                        num(o, "maxPerMinute", 2),
                        headers);
            } catch (Throwable t) {
                lastError = "配置读取失败";
                Log.warn("[SAY] 读取 llm.json 失败：" + t);
                cfg = Config.disabled();
            }
        }
    }

    private void maybeReload() {
        Path f = file();
        try {
            long m = Files.exists(f) ? Files.getLastModifiedTime(f).toMillis() : -1;
            if (cfgPath == null || !f.equals(cfgPath) || m != cfgMtime) reload();
        } catch (Throwable ignored) {
        }
    }

    /* ------------------------------------------------------------ 状态 --- */

    public String status() {
        maybeReload();
        synchronized (lock) {
            LLMProtocol.Style style = style();
            LLMProviders.Preset p = LLMProviders.get(cfg.provider());
            String endpoint = LLMProviders.endpoint(new LLMProviders.Preset(p.id(),
                    baseUrl(p), style, p.models(), p.extraHeaders()), style);
            String host = endpoint;
            try {
                host = URI.create(endpoint).getHost();
            } catch (Throwable ignored) {
            }
            long coolLeft = Math.max(0, cfg.cooldownSec() - (System.currentTimeMillis() - lastAt) / 1000);
            return "enabled=" + enabled() + " provider=" + p.id() + " style=" + style.id()
                    + " model=" + cfg.model() + " key=" + (key().isBlank() ? "unset" : "set")
                    + " endpoint=" + host + " cooldown=" + coolLeft + "s"
                    + (lastLine == null ? "" : " last=\"" + lastLine + "\"")
                    + (lastError == null ? "" : " lastError=" + lastError);
        }
    }

    private boolean enabled() {
        return testEnabled != null ? testEnabled : cfg.enabled();
    }

    private String key() {
        return cfg.apiKey() == null ? "" : cfg.apiKey();
    }

    private LLMProtocol.Style style() {
        if (testStyle != null) return testStyle;
        LLMProviders.Preset p = LLMProviders.get(cfg.provider());
        if (cfg.protocol() == null || cfg.protocol().isBlank()
                || "auto".equalsIgnoreCase(cfg.protocol())) {
            return p.defaultStyle();
        }
        return LLMProtocol.Style.parse(cfg.protocol());
    }

    private String baseUrl(LLMProviders.Preset p) {
        return cfg.baseUrl() != null && !cfg.baseUrl().isBlank() ? cfg.baseUrl() : p.baseUrl();
    }

    private int cooldownSec() {
        return testCooldown != null ? testCooldown : cfg.cooldownSec();
    }

    public void setEnabled(boolean on) {
        testEnabled = on;
    }

    /* ------------------------------------------------------------ 触发 --- */

    /** 由 BrainRunner 在陪伴决策后调用（异步，不阻塞 tick） */
    public void maybeSpeak(ServerPlayer p, String playerName, String context) {
        maybeReload();
        if (p == null || playerName == null) return;
        synchronized (lock) {
            if (!enabled()) return;
            if (!isLocalPreset() && key().isBlank()) return;
            if (!cooldownOk()) return;
            if (!quotaOk()) return;
            lastAt = System.currentTimeMillis();
        }
        String ctx = context == null ? "" : context;
        executor().submit(() -> {
            try {
                String reply = request(ctx);
                String line = LLMProtocol.clean(LLMProtocol.parseReply(style(), reply),
                        cfg.maxChars());
                if (line == null) {
                    lastError = "empty";
                    return;
                }
                deliver(p, line);
            } catch (Throwable t) {
                lastError = String.valueOf(t.getMessage());
                Log.warn("[SAY] 生成失败：" + t.getMessage());
            }
        });
    }

    private boolean isLocalPreset() {
        String id = cfg.provider() == null ? "" : cfg.provider().toLowerCase();
        return id.equals("unsloth") || id.equals("player2") || id.equals("custom");
    }

    private boolean cooldownOk() {
        return System.currentTimeMillis() - lastAt >= Math.max(0, cooldownSec()) * 1000L;
    }

    private boolean quotaOk() {
        long now = System.currentTimeMillis();
        while (!sentTimes.isEmpty() && now - sentTimes.peekFirst() > 60_000) sentTimes.pollFirst();
        return sentTimes.size() < Math.max(1, cfg.maxPerMinute());
    }

    private void deliver(ServerPlayer p, String line) {
        synchronized (lock) {
            if (recentLines.contains(line)) {
                lastError = "dup";
                return;
            }
            recentLines.addLast(line);
            while (recentLines.size() > 5) recentLines.pollFirst();
            lastLine = line;
            lastError = null;
            sentTimes.addLast(System.currentTimeMillis());
        }
        var server = ServerEvents.server();
        if (server != null) {
            server.execute(() -> {
                try {
                    com.dshmc.server.ServerInteract.say(p, line);
                    Log.info("[SAY] " + line);
                } catch (Throwable t) {
                    Log.warn("[SAY] 发送失败：" + t);
                }
            });
        }
    }

    /** 发请求，返回原始响应体（非 2xx 抛异常，只带状态码） */
    private String request(String context) throws Exception {
        if (testTransport != null) return testTransport.apply(context);
        LLMProtocol.Style st = style();
        LLMProviders.Preset p = LLMProviders.get(cfg.provider());
        String url = LLMProviders.endpoint(new LLMProviders.Preset(p.id(), baseUrl(p), st,
                p.models(), p.extraHeaders()), st);
        String body = LLMProtocol.buildBody(st, cfg.model(), instructions(), context, 64);
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(500, cfg.timeoutMs())))
                .build();
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(Math.max(500, cfg.timeoutMs())))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (!key().isBlank()) b.header("Authorization", "Bearer " + key());
        for (var e : p.extraHeaders().entrySet()) b.header(e.getKey(), e.getValue());
        for (var e : cfg.extraHeaders().entrySet()) b.header(e.getKey(), e.getValue());
        HttpResponse<String> r = client.send(b.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (r.statusCode() / 100 != 2) {
            throw new IllegalStateException("HTTP " + r.statusCode());
        }
        return r.body();
    }

    private static String instructions() {
        return "你在 Minecraft 里扮演一个普通玩家 Sakura，正在和另一个玩家一起玩。"
                + "只输出一句很短的中文口语（不超过 28 个字），可以提到你看到/正在做的事；"
                + "不要用 emoji，不要提 AI、模型、提示词，不要列清单，不要每次都问问题，"
                + "不要编造未给出的事实，不要承诺做不到的事。直接输出这句话本身。";
    }

    /** 给模型的上下文（从世界状态拼） */
    public static String contextOf(ServerPlayer p, String playerName, Decide.Decision d) {
        if (p == null) return "";
        StringBuilder sb = new StringBuilder();
        long tod = ((net.minecraft.server.level.ServerLevel) p.level()).getDayTime() % 24000L;
        sb.append(tod >= 13000 && tod <= 23000 ? "现在是夜里。" : "现在是白天。");
        sb.append("你的血量 ").append(Math.round(p.getHealth())).append("/20。");
        ServerPlayer other = com.dshmc.server.ServerInteract.nearestPlayer(p, 24);
        if (other != null) {
            sb.append("玩家就在旁边（").append(Math.round(p.distanceTo(other))).append(" 格）。");
        }
        if (d != null) {
            sb.append("你正打算：").append(d.rule()).append("。");
        }
        try {
            var share = Memory.get().lastShared(playerName);
            if (share != null) {
                sb.append("上次一起：").append(share.what()).append("。");
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    /* ------------------------------------------------------------ 测试 --- */

    public void setTestTransport(Function<String, String> transport) {
        testTransport = transport;
    }

    /** 真发一次（给 /dshmc talk test 用；同步、会走网络，失败只返回 null） */
    public String trySpeakNow(ServerPlayer p, String playerName, String context) {
        maybeReload();
        if (p == null || !enabled()) return null;
        if (!isLocalPreset() && key().isBlank()) return null;
        try {
            String reply = request(context);
            String line = LLMProtocol.clean(LLMProtocol.parseReply(style(), reply),
                    cfg.maxChars());
            if (line == null) {
                lastError = "empty";
                return null;
            }
            deliver(p, line);
            return line;
        } catch (Throwable t) {
            lastError = String.valueOf(t.getMessage());
            Log.warn("[SAY] 试说失败：" + t.getMessage());
            return null;
        }
    }

    public void setTestEnabled(boolean on) {
        testEnabled = on;
    }

    public void setTestStyle(LLMProtocol.Style style) {
        testStyle = style;
    }

    public void setTestCooldown(int sec) {
        testCooldown = sec;
    }

    /** 同步"说一句"：只给自检用，不会真的发 HTTP（需先 setTestTransport） */
    public String trySpeakForTest(ServerPlayer p, String playerName, String context) {
        synchronized (lock) {
            if (!enabled()) return null;
            if (!cooldownOk()) return null;
            if (!quotaOk()) return null;
            lastAt = System.currentTimeMillis();
        }
        try {
            String raw = testTransport == null
                    ? "{\"output_text\":\"嗯\"}" : testTransport.apply(context);
            String line = LLMProtocol.clean(LLMProtocol.parseReply(style(), raw), cfg.maxChars());
            if (line == null) return null;
            synchronized (lock) {
                if (recentLines.contains(line)) {
                    lastError = "dup";
                    return null;
                }
                recentLines.addLast(line);
                while (recentLines.size() > 5) recentLines.pollFirst();
                lastLine = line;
                sentTimes.addLast(System.currentTimeMillis());
            }
            var server = ServerEvents.server();
            if (server != null) server.execute(() -> com.dshmc.server.ServerInteract.say(p, line));
            Log.info("[SAY] (test) " + line);
            return line;
        } catch (Throwable t) {
            lastError = String.valueOf(t.getMessage());
            return null;
        }
    }

    public void resetForTest() {
        synchronized (lock) {
            testEnabled = null;
            testCooldown = null;
            testStyle = null;
            testTransport = null;
            lastAt = 0;
            lastLine = null;
            lastError = null;
            recentLines.clear();
            sentTimes.clear();
        }
    }

    public void shutdown() {
        synchronized (lock) {
            if (io != null) {
                io.shutdownNow();
                io = null;
            }
        }
    }

    private ExecutorService executor() {
        synchronized (lock) {
            if (io == null) {
                io = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "dshmc-say");
                    t.setDaemon(true);
                    return t;
                });
            }
            return io;
        }
    }

    /* ---------------------------------------------------------- JSON 小工具 --- */

    private static String str(JsonObject o, String k, String d) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : d;
    }

    private static boolean bool(JsonObject o, String k, boolean d) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsBoolean() : d;
    }

    private static int num(JsonObject o, String k, int d) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsInt() : d;
    }
}
