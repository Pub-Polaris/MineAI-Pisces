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
    /** 最近听到的聊天：from|text|t */
    private final Deque<String[]> heard = new ArrayDeque<>();
    /** 多轮对话记忆（最近几轮，正文进 prompt；不持久化，重启清空） */
    private final Deque<String> dialog = new ArrayDeque<>();
    private static final int DIALOG_MAX = 6;
    private int chatExchanges = 0;
    /** M3 统计：收到的聊天 / 被点名(或问句) / 实际回出去的 */
    private long chatSeen = 0;
    private long chatAddressed = 0;
    private long chatReplied = 0;
    /** 关系量化：每回一句 +1（跨重启保留，M3） */
    private long familiarity = 0;
    /** 是否回应"被点名/问句"（llm.json 的 replyToChat，默认开） */
    private volatile boolean replyChat = true;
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
                replyChat = bool(o, "replyToChat", true);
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
                    + " familiarity=" + familiarity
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

    /** 开/关说话（写回 llm.json，重启后保持） */
    public void setEnabled(boolean on) {
        synchronized (lock) {
            testEnabled = null;
            cfg = new Config(on, cfg.provider(), cfg.model(), cfg.apiKey(), cfg.protocol(),
                    cfg.baseUrl(), cfg.timeoutMs(), cfg.cooldownSec(), cfg.maxChars(),
                    cfg.maxPerMinute(), cfg.extraHeaders());
        }
        persist();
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
            noteDialog("樱：" + line);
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
        sb.append("你现在的心情：").append(com.dshmc.brain.Mood.current()).append("。");
        ServerPlayer other = com.dshmc.server.ServerInteract.nearestPlayer(p, 24);
        if (other != null) {
            sb.append("玩家就在旁边（").append(Math.round(p.distanceTo(other))).append(" 格）。");
        }
        if (d != null) {
            sb.append("你正打算：").append(d.rule()).append("。");
        }
        try {
            var h = com.dshmc.bridge.Say.get().recentHeard(3);
            if (!h.isEmpty()) sb.append("最近听到：").append(String.join(" / ", h)).append("。");
        } catch (Throwable ignored) {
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

    /** 供应商表格（玩家在游戏里自己挑） */
    public String providersTable() {
        maybeReload();
        StringBuilder sb = new StringBuilder();
        sb.append("§eLLM 供应商§7（当前：").append(cfg.provider())
                .append(" · ").append(style().id()).append("）\n");
        for (String id : LLMProviders.ids()) {
            LLMProviders.Preset p = LLMProviders.get(id);
            boolean ok;
            synchronized (lock) {
                Long at = probedAt.get(id);
                ok = at != null && System.currentTimeMillis() - at < 60_000
                        && Boolean.TRUE.equals(probed.get(id));
            }
            sb.append(ok ? "§a" : "§c").append(id).append("§7 · ")
                    .append(p.defaultStyle().id()).append(" · ").append(p.baseUrl());
            if (!p.extraHeaders().isEmpty()) sb.append(" · headers");
            if (id.equalsIgnoreCase(cfg.provider())) sb.append(" §e←当前");
            sb.append("\n");
        }
        sb.append("§7绿=能拉到 /models 在线列表，红=拉不到（检查 key/端点/本地服务）\n");
        sb.append("§7/dshmc talk provider <id> 选供应商；/dshmc talk models 看在线模型；"
                + "/dshmc talk model <名字> 选模型");
        return sb.toString();
    }

    /** 选供应商（写回 llm.json；模型自动换成该预设的默认第一个） */
    public boolean setProvider(String id) {
        if (id == null || id.isBlank()) return false;
        String want = id.trim().toLowerCase();
        boolean found = false;
        for (String x : LLMProviders.ids()) {
            if (x.equals(want)) {
                found = true;
                break;
            }
        }
        if (!found) return false;
        synchronized (lock) {
            LLMProviders.Preset p = LLMProviders.get(want);
            String model = cfg.model();   // 模型名由 /dshmc talk models 现场拉、由玩家选
            cfg = new Config(cfg.enabled(), p.id(), model, cfg.apiKey(), cfg.protocol(),
                    cfg.baseUrl(), cfg.timeoutMs(), cfg.cooldownSec(), cfg.maxChars(),
                    cfg.maxPerMinute(), cfg.extraHeaders());
        }
        persist();
        return true;
    }

    private List<String> cachedModels = null;
    private long cachedAt = 0;
    private String cachedFor = null;
    /** 供应商能否拉到 /models（绿色=能，红色=不能），60s 缓存 */
    private final Map<String, Boolean> probed = new LinkedHashMap<>();
    private final Map<String, Long> probedAt = new LinkedHashMap<>();

    /** 从供应商的 /models 拉模型列表（缓存 60s；失败返回空） */
    public List<String> fetchModels() {
        maybeReload();
        LLMProviders.Preset p = LLMProviders.get(cfg.provider());
        String base = baseUrl(p);
        String key = p.id() + "|" + base;
        long now = System.currentTimeMillis();
        synchronized (lock) {
            if (cachedModels != null && key.equals(cachedFor) && now - cachedAt < 60_000) {
                return cachedModels;
            }
        }
        try {
            String url = base;
            while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
            url = url + "/models";
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(5000)).build();
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(5000)).GET();
            if (!key().isBlank()) b.header("Authorization", "Bearer " + key());
            for (var e : p.extraHeaders().entrySet()) b.header(e.getKey(), e.getValue());
            for (var e : cfg.extraHeaders().entrySet()) b.header(e.getKey(), e.getValue());
            HttpResponse<String> r = client.send(b.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (r.statusCode() / 100 != 2) {
                lastError = "models HTTP " + r.statusCode();
                return List.of();
            }
            List<String> list = LLMProtocol.parseModels(r.body());
            synchronized (lock) {
                cachedModels = list;
                cachedAt = now;
                cachedFor = key;
            }
            return list;
        } catch (Throwable t) {
            lastError = "models: " + t.getMessage();
            return List.of();
        }
    }

    /** 模型表格：优先供应商在线列表，失败用预设兜底 */
    public String modelsTable() {
        maybeReload();
        LLMProviders.Preset p = LLMProviders.get(cfg.provider());
        List<String> live = fetchModels();
        StringBuilder sb = new StringBuilder();
        sb.append("§e模型§7（").append(p.id()).append(" · ")
                .append(style().id()).append("）");
        if (live.isEmpty()) {
            // 用户要求：不用任何兜底 —— 拿不到就报错，不显示内置列表
            sb.append("§c拿不到模型列表§7（")
                    .append(lastError == null ? "未知原因" : lastError)
                    .append("）；不提供兜底。检查 key / endpoint / 网络。");
        } else {
            sb.append("§7 在线 ").append(live.size()).append(" 个：\n");
            int n = 0;
            for (String m : live) {
                if (n++ >= 40) {
                    sb.append("§7… 还有 ").append(live.size() - 40).append(" 个\n");
                    break;
                }
                sb.append("§a").append(m).append("\n");
            }
            sb.append("§7/dshmc talk model <名字> 选它");
        }
        return sb.toString();
    }

    /** 后台探测每个供应商的 /models（并发、最多等 4s），完成回调；不阻塞服务端 tick */
    public void probeProviders(Runnable done) {
        Thread th = new Thread(() -> {
            try {
                maybeReload();
                HttpClient probe = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofMillis(1200)).build();
                var pool = java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
                    Thread x = new Thread(r, "dshmc-models-probe");
                    x.setDaemon(true);
                    return x;
                });
                java.util.List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
                for (String id : LLMProviders.ids()) {
                    fs.add(pool.submit(() -> {
                        LLMProviders.Preset p = LLMProviders.get(id);
                        boolean ok = false;
                        try {
                            String base = baseUrl(p);
                            while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
                            String url = base + "/models";
                            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                                    .timeout(Duration.ofMillis(1200)).GET();
                            if (!key().isBlank()) b.header("Authorization", "Bearer " + key());
                            for (var e : p.extraHeaders().entrySet()) {
                                b.header(e.getKey(), e.getValue());
                            }
                            HttpResponse<String> r = probe.send(b.build(),
                                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                            ok = r.statusCode() / 100 == 2
                                    && !LLMProtocol.parseModels(r.body()).isEmpty();
                        } catch (Throwable ignored) {
                        }
                        synchronized (lock) {
                            probed.put(id, ok);
                            probedAt.put(id, System.currentTimeMillis());
                        }
                    }));
                }
                pool.shutdown();
                pool.awaitTermination(4, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Throwable ignored) {
            }
            if (done != null) done.run();
        }, "dshmc-models-probe-all");
        th.setDaemon(true);
        th.start();
    }

    /** 选模型（写回 llm.json） */
    public boolean setModel(String model) {
        if (model == null || model.isBlank()) return false;
        synchronized (lock) {
            cfg = new Config(cfg.enabled(), cfg.provider(), model.trim(), cfg.apiKey(),
                    cfg.protocol(), cfg.baseUrl(), cfg.timeoutMs(), cfg.cooldownSec(),
                    cfg.maxChars(), cfg.maxPerMinute(), cfg.extraHeaders());
        }
        persist();
        return true;
    }

    /** 写回 llm.json（保留 key；只给玩家在游戏里选供应商/模型用） */
    private void persist() {
        try {
            Path f = file();
            Files.createDirectories(f.getParent());
            JsonObject o = new JsonObject();
            o.addProperty("enabled", cfg.enabled());
            o.addProperty("provider", cfg.provider());
            o.addProperty("model", cfg.model());
            o.addProperty("apiKey", cfg.apiKey());
            o.addProperty("protocol", cfg.protocol());
            o.addProperty("baseUrl", cfg.baseUrl());
            o.addProperty("timeoutMs", cfg.timeoutMs());
            o.addProperty("cooldownSec", cfg.cooldownSec());
            o.addProperty("maxChars", cfg.maxChars());
            o.addProperty("maxPerMinute", cfg.maxPerMinute());
            o.addProperty("replyToChat", replyChat);
            JsonObject h = new JsonObject();
            for (var e : cfg.extraHeaders().entrySet()) h.addProperty(e.getKey(), e.getValue());
            o.add("extraHeaders", h);
            String json = new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(o);
            Files.writeString(f, json, StandardCharsets.UTF_8);
            cfgMtime = Files.getLastModifiedTime(f).toMillis();
            cfgPath = f;
        } catch (Throwable t) {
            Log.warn("[SAY] 写 llm.json 失败：" + t);
        }
    }

    /* ------------------------------------------------------------ 听聊天 --- */

    /** 服务端收到一条聊天（ServerEvents.onChat 调用） */
    public void onChat(ServerPlayer sender, String from, String text) {
        if (sender == null || from == null || text == null) return;
        // 自己说的话不当成"听到的聊天"
        try {
            ServerPlayer self = com.dshmc.server.FakePlayer.current();
            if (self != null && self.getUUID().equals(sender.getUUID())) return;
        } catch (Throwable ignored) {
        }
        noteHeard(from, text);
        synchronized (lock) { chatSeen++; }
        boolean addressed = isAddressedToHer(text);
        if (addressed) synchronized (lock) { chatAddressed++; }
        if (!replyChat || !enabled()) return;
        if (!addressed) return;
        ServerPlayer target = findPlayerByName(sender, from);
        if (target == null) return;
        noteDialog("他：" + text);
        synchronized (lock) {
                chatReplied++;
                familiarity++;
            }
        maybeSpeak(target, from, "他刚说：" + text + "。"
                + dialogContext() + contextOf(target, from, null));
    }

    /** 只记，不说（任何聊天都进上下文） */
    public void noteHeard(String from, String text) {
        if (text == null) return;
        synchronized (lock) {
            heard.addLast(new String[]{from == null ? "?" : from, text.trim(),
                    String.valueOf(System.currentTimeMillis())});
            while (heard.size() > 10) heard.pollFirst();
        }
    }

    public boolean isReplyChat() {
        return replyChat;
    }

    public void setReplyChat(boolean on) {
        replyChat = on;
        try {
            persist();
        } catch (Throwable ignored) {
        }
    }

    /** 被点名、或者在问她（问号/吗/在吗） */
    private static boolean isAddressedToHer(String text) {
        if (text == null) return false;
        String t = text.trim();
        if (t.isEmpty()) return false;
        if (t.contains("Sakura") || t.contains("sakura") || t.contains("樱")) return true;
        return t.endsWith("?") || t.endsWith("？") || t.contains("吗")
                || t.contains("在不在") || t.contains("在吗");
    }

    private static ServerPlayer findPlayerByName(ServerPlayer near, String name) {
        try {
            var server = ServerEvents.server();
            if (server == null) return null;
            ServerPlayer p = server.getPlayerList().getPlayerByName(name);
            if (p != null) return p;
        } catch (Throwable ignored) {
        }
        return near;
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

    private Boolean testReplyChat = null;

    public void setTestReplyChat(boolean on) {
        testReplyChat = on;
    }

    /** 自检用：模拟收到一条聊天；被点名才回（同步、走 testTransport） */
    public String tryReplyForTest(ServerPlayer p, String from, String text) {
        noteHeard(from, text);
        boolean on = testReplyChat != null ? testReplyChat : replyChat;
        if (!on || !isAddressedToHer(text)) return null;
        noteDialog("他：" + text);
        String line = trySpeakForTest(p, from, "他刚说：" + text + "。"
                + dialogContext() + contextOf(p, from, null));
        if (line != null) {
            synchronized (lock) {
                chatExchanges++;
                chatAddressed++;
                chatReplied++;
                chatSeen++;
                familiarity++;
            }
        }
        return line;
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

    /** 记一轮对话（最多 DIALOG_MAX 条） */
    private void noteDialog(String turn) {
        if (turn == null || turn.isBlank()) return;
        synchronized (lock) {
            dialog.addLast(turn.trim());
            while (dialog.size() > DIALOG_MAX) dialog.pollFirst();
        }
    }

    /** 默认记忆文件：<gameDir>/dshmc/say_memory.json */
    public static java.nio.file.Path defaultMemoryPath() {
        return net.neoforged.fml.loading.FMLPaths.GAMEDIR.get()
                .resolve("dshmc").resolve("say_memory.json");
    }

    /** 保存对话记忆（JSON；失败只记日志不抛） */
    public void saveMemory(java.nio.file.Path path) {
        try {
            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            o.addProperty("v", 1);
            o.addProperty("exchanges", chatExchanges);
            o.addProperty("chatSeen", chatSeen);
            o.addProperty("chatAddressed", chatAddressed);
            o.addProperty("chatReplied", chatReplied);
            o.addProperty("familiarity", familiarity);
            com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
            synchronized (lock) {
                for (String d : dialog) arr.add(d);
            }
            o.add("dialog", arr);
            java.nio.file.Files.createDirectories(path.getParent());
            com.google.gson.Gson g = new com.google.gson.GsonBuilder()
                    .setPrettyPrinting().create();
            java.nio.file.Files.writeString(path, g.toJson(o),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            Log.warn("[SAY] 保存对话记忆失败：" + t);
        }
    }

    /** 读回对话记忆（文件不存在/坏就保持空）；返回是否读到了东西 */
    public boolean loadMemory(java.nio.file.Path path) {
        try {
            if (!java.nio.file.Files.isRegularFile(path)) return false;
            String text = java.nio.file.Files.readString(path,
                    java.nio.charset.StandardCharsets.UTF_8);
            com.google.gson.JsonObject o = com.google.gson.JsonParser
                    .parseString(text).getAsJsonObject();
            if (o.has("exchanges")) chatExchanges = o.get("exchanges").getAsInt();
            if (o.has("chatSeen")) chatSeen = o.get("chatSeen").getAsLong();
            if (o.has("chatAddressed")) chatAddressed = o.get("chatAddressed").getAsLong();
            if (o.has("chatReplied")) chatReplied = o.get("chatReplied").getAsLong();
            if (o.has("familiarity")) familiarity = o.get("familiarity").getAsLong();
            synchronized (lock) {
                dialog.clear();
                if (o.has("dialog")) {
                    for (com.google.gson.JsonElement e : o.getAsJsonArray("dialog")) {
                        String s = e.getAsString();
                        if (s != null && !s.isBlank()) dialog.addLast(s);
                        while (dialog.size() > DIALOG_MAX) dialog.pollFirst();
                    }
                }
            }
            return true;
        } catch (Throwable t) {
            Log.warn("[SAY] 读取对话记忆失败：" + t);
            return false;
        }
    }

    /** 最近对话（拼进 prompt；没有时为空串） */
    public String dialogContext() {
        synchronized (lock) {
            if (dialog.isEmpty()) return "";
            return "最近对话：" + String.join("；", dialog) + "。";
        }
    }

    /** M3 统计快照（chatSeen/Addressed/Replied） */
    /** 关系量化（目前只按回复轮数累计；设计见 docs/DSH/关系量化_261202.md） */
    public long familiarity() {
        synchronized (lock) {
            return familiarity;
        }
    }

    public long[] chatStats() {
        synchronized (lock) {
            return new long[]{chatSeen, chatAddressed, chatReplied};
        }
    }

    /** 已经聊过几轮（自检/状态用） */
    public int chatExchanges() {
        synchronized (lock) {
            return chatExchanges;
        }
    }

    /** 最近听到的聊天（带说话人），最多 n 条 */
    public java.util.List<String> recentHeard(int n) {
        synchronized (lock) {
            java.util.List<String> out = new java.util.ArrayList<>();
            var it = heard.descendingIterator();
            while (it.hasNext() && out.size() < n) {
                String[] h = it.next();
                out.add(h[0] + "：" + h[1]);
            }
            java.util.Collections.reverse(out);
            return out;
        }
    }

    public void resetForTest() {
        synchronized (lock) {
            testEnabled = null;
            testCooldown = null;
            testStyle = null;
            testTransport = null;
            dialog.clear();
            chatExchanges = 0;
            chatSeen = 0;
            chatAddressed = 0;
            chatReplied = 0;
            familiarity = 0;
            lastAt = 0;
            lastLine = null;
            lastError = null;
            recentLines.clear();
            sentTimes.clear();
            heard.clear();
            testReplyChat = null;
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
