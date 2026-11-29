package com.dshmc.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 到 DSH 的连接。
 *
 * 用 **HTTP 回转** 而不是 WebSocket：mod 每 N tick 把状态 POST 上去，插件在同一个
 * 响应里带回待执行的命令。好处是两端都极简、没有帧解析、没有重连状态机；
 * 坏处是有最多一个 tick 组的延迟（默认 4 tick ≈ 200ms），对我们够用。
 *
 * 线程纪律：
 *   · 请求/响应回调线程 **不是** 客户端主线程，不能碰 Minecraft 状态。
 *   · 所以回调只把命令塞进队列，真正执行在 tick()（主线程）里。
 */
public final class BridgeClient {

    private static final BridgeClient INSTANCE = new BridgeClient();
    private static final Gson GSON = new Gson();

    public static BridgeClient get() {
        return INSTANCE;
    }

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(1500))
            .build();

    /** 待执行命令（HTTP 响应里带回的，主线程消费） */
    private final Queue<JsonObject> inbound = new ConcurrentLinkedQueue<>();
    /** 待回传的执行结果（下一轮 POST 一并带上） */
    private final Queue<JsonObject> results = new ConcurrentLinkedQueue<>();

    private final AtomicBoolean inFlight = new AtomicBoolean(false);

    private int tickCount;
    private int okCount;
    private int failCount;
    private long nextPostAt;
    private int backoffMs = 200;

    private BridgeClient() {}

    /* ------------------------------------------------------------ 生命周期 --- */

    public void start() {
        Log.info("DSH bridge 已加载 → " + Config.url());
    }

    /** 每客户端 tick（约 20 次/秒）调用。 */
    public void tick() {
        // 🔴 客户端半边默认不工作（见 Config.CLIENT_BOT）：
        //    不驱动本地玩家、不扫描、不上报。你自己的客户端因此完全不受影响。
        if (!Config.CLIENT_BOT) return;
        tickCount++;

        // 0) 先应用"意图"：走路、挖掘进度、盯着谁 —— 必须在主线程、每 tick 都跑
        try {
            CommandExecutor.tick(net.minecraft.client.Minecraft.getInstance());
        } catch (Throwable t) {
            Log.error("应用意图失败", t);
        }

        // 1) 再执行上一轮拿到的命令（必须在主线程）
        JsonObject cmd;
        while ((cmd = inbound.poll()) != null) {
            try {
                JsonObject res = CommandExecutor.execute(cmd);
                // 🔴 必须把命令的 id 原样回填：DSH 按 id 匹配回复，
                //    少了它每条回复都会被丢弃，表现为"客户端 N 秒内没有回报"。
                if (res != null && cmd.has("id")) {
                    res.addProperty("id", cmd.get("id").getAsString());
                }
                results.add(res);
            } catch (Throwable t) {
                Log.error("执行命令失败: " + cmd, t);
                JsonObject err = new JsonObject();
                err.addProperty("id", cmd.has("id") ? cmd.get("id").getAsString() : "");
                err.addProperty("ok", false);
                err.addProperty("error", String.valueOf(t));
                results.add(err);
            }
        }

        // 2) 到点就上报一次
        long now = System.currentTimeMillis();
        if (now < nextPostAt) return;
        if (!inFlight.compareAndSet(false, true)) return;
        post(now);
    }

    private void post(long now) {
        JsonObject payload;
        try {
            payload = StateProvider.snapshot();
        } catch (Throwable t) {
            Log.error("构造状态失败", t);
            inFlight.set(false);
            nextPostAt = now + 1000;
            return;
        }
        payload.addProperty("type", "state");
        payload.addProperty("mod", "dshmc");
        payload.addProperty("version", Config.VERSION);

        JsonArray res = new JsonArray();
        JsonObject r;
        while ((r = results.poll()) != null) res.add(r);
        payload.add("results", res);

        HttpRequest req = HttpRequest.newBuilder(URI.create(Config.url()))
                .timeout(Duration.ofMillis(2500))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(payload)))
                .build();

        CompletableFuture<HttpResponse<String>> fut =
                http.sendAsync(req, HttpResponse.BodyHandlers.ofString());

        fut.whenComplete((resp, err) -> {
            inFlight.set(false);
            if (err != null || resp == null) {
                failCount++;
                backoffMs = Math.min(3000, backoffMs * 2);
                nextPostAt = System.currentTimeMillis() + backoffMs;
                if (failCount == 1 || failCount % 50 == 0) {
                    Log.warn("连不上 DSH（第 " + failCount + " 次）：" + err);
                }
                return;
            }
            if (resp.statusCode() != 200) {
                failCount++;
                nextPostAt = System.currentTimeMillis() + backoffMs;
                if (failCount <= 3) Log.warn("DSH 返回 HTTP " + resp.statusCode());
                return;
            }
            okCount++;
            if (okCount == 1) {
                backoffMs = 200;
                Log.info("已和 DSH 建立通信");
            }
            nextPostAt = System.currentTimeMillis() + Config.postIntervalMs();
            try {
                JsonElement el = JsonParser.parseString(resp.body());
                if (el.isJsonObject()) {
                    JsonObject o = el.getAsJsonObject();
                    if (o.has("commands") && o.get("commands").isJsonArray()) {
                        for (JsonElement c : o.getAsJsonArray("commands")) {
                            if (c.isJsonObject()) inbound.add(c.getAsJsonObject());
                        }
                    }
                }
            } catch (Throwable t) {
                Log.warn("解析 DSH 响应失败: " + t);
            }
        });
    }

    /** 给命令执行器用：查当前是否已连上（最近一次 POST 是否成功） */
    public boolean isUp() {
        return okCount > 0 && failCount == 0;
    }
}
