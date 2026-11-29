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
