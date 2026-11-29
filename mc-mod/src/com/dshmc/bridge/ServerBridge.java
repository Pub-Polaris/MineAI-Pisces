package com.dshmc.bridge;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/**
 * 服务端 HTTP 端点（只在服务端生命周期内监听）。
 *
 * 和客户端桥（18765，mod 主动往外 POST）不同，这里是**被动等 DSH 来读**：
 *   GET /dshmc/server/state            → 服务端权威状态快照（缓存字符串）
 *   GET /dshmc/server/events?since=N   → 游标之后的原生事件
 *
 * 为什么要单独一个端口：客户端桥是"客户端推"，服务端桥是"DSH 拉"。
 * 两者生命周期、方向、数据权威性都不同，混在一起会互相拖累。
 */
public final class ServerBridge {

    private ServerBridge() {}

    private static final int PORT = Integer.getInteger("dshmc.serverPort", 18766);
    private static HttpServer http;

    public static synchronized void start() {
        if (http != null) return;
        try {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
            http.setExecutor(Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "dshmc-server-bridge");
                t.setDaemon(true);
                return t;
            }));
            http.createContext("/dshmc/server/state", ServerBridge::handleState);
            http.createContext("/dshmc/server/events", ServerBridge::handleEvents);
            http.createContext("/dshmc/server/command", ServerBridge::handleCommand);
            http.start();
            Log.info("服务端 HTTP 已监听 http://127.0.0.1:" + PORT);
        } catch (Throwable t) {
            Log.error("服务端 HTTP 启动失败（端口 " + PORT + "）", t);
            http = null;
        }
    }

    public static synchronized void stop() {
        if (http == null) return;
        try {
            http.stop(0);
        } catch (Throwable ignored) {
        }
        http = null;
    }

    /* ---------------------------------------------------------------- 处理 --- */

    private static void handleState(HttpExchange ex) {
        try {
            // 只读缓存字符串，不碰世界数据 —— 避免跨线程
            send(ex, 200, ServerEvents.stateJson());
        } catch (Throwable t) {
            send(ex, 500, "{\"ok\":false,\"error\":\"state failed\"}");
        }
    }

    private static void handleEvents(HttpExchange ex) {
        try {
            String q = ex.getRequestURI().getQuery();
            long since = 0;
            if (q != null) {
                for (String kv : q.split("&")) {
                    if (kv.startsWith("since=")) {
                        try {
                            since = Long.parseLong(kv.substring(6));
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }
            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            o.addProperty("ok", true);
            o.addProperty("next", ServerEvents.currentSeq());
            o.add("events", ServerEvents.eventsSince(since));
            send(ex, 200, o.toString());
        } catch (Throwable t) {
            send(ex, 500, "{\"ok\":false,\"error\":\"events failed\"}");
        }
    }

    /**
     * POST /dshmc/server/command  {"cmd":"say 你好"} 或纯文本 "say 你好"
     *
     * 把指令投递到**服务端线程**执行（HTTP 线程不碰世界）。这样 DSH/curl 能触发所有
     * `/dshmc` 交互（say/follow/place/craft/chest/furnace/status/trace/...）。
     */
    private static void handleCommand(HttpExchange ex) {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                send(ex, 405, "{\"ok\":false,\"error\":\"POST only\"}");
                return;
            }
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).trim();
            String cmd = body;
            if (body.startsWith("{")) {
                var o = com.google.gson.JsonParser.parseString(body).getAsJsonObject();
                cmd = o.has("cmd") && !o.get("cmd").isJsonNull() ? o.get("cmd").getAsString() : "";
            }
            if (cmd.isBlank()) {
                send(ex, 400, "{\"ok\":false,\"error\":\"empty cmd\"}");
                return;
            }
            if (cmd.startsWith("/")) cmd = cmd.substring(1);
            if (!cmd.startsWith("dshmc ")) cmd = "dshmc " + cmd;
            var server = ServerEvents.server();
            if (server == null) {
                send(ex, 503, "{\"ok\":false,\"error\":\"server not started\"}");
                return;
            }
            final String finalCmd = cmd;
            server.execute(() -> {
                try {
                    var source = server.createCommandSourceStack().withSuppressedOutput();
                    server.getCommands().getDispatcher().execute(finalCmd, source);
                } catch (Throwable t) {
                    Log.warn("[BRIDGE] 指令执行失败 " + finalCmd + "：" + t);
                }
            });
            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            o.addProperty("ok", true);
            o.addProperty("queued", finalCmd);
            send(ex, 200, o.toString());
        } catch (Throwable t) {
            send(ex, 500, "{\"ok\":false,\"error\":\"command failed\"}");
        }
    }

    private static void send(HttpExchange ex, int code, String body) {
        try {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(code, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        } catch (Throwable ignored) {
        } finally {
            ex.close();
        }
    }
}
