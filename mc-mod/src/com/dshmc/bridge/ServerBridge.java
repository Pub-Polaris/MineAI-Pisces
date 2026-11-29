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
            // MCP（JSON-RPC 2.0，Streamable HTTP 的最简无状态子集）：DSH 可以把游戏当工具用
            http.createContext("/mcp", ServerBridge::handleMcp);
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

    /* ------------------------------------------------------------ MCP --- */

    /**
     * POST /mcp —— MCP server（JSON-RPC 2.0，无状态）。
     *
     * 支持：initialize / notifications/initialized / ping / tools/list / tools/call。
     * 工具调用会投递到**服务端线程**执行（HTTP 线程不碰世界），同步等结果（≤8s）。
     *
     * 这不是完整 MCP（不做 SSE 流、不做 session、不支持 sampling/elicitation），
     * 但 DSH 的 MCP 客户端用 stdio 或 Streamable HTTP 的普通请求-响应即可接上。
     */
    private static void handleMcp(HttpExchange ex) {
        String id = "null";
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                send(ex, 405, "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32000,\"message\":\"POST only\"}}");
                return;
            }
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).trim();
            var req = com.google.gson.JsonParser.parseString(body).getAsJsonObject();
            if (req.has("id") && !req.get("id").isJsonNull()) id = req.get("id").toString();
            String method = req.has("method") ? req.get("method").getAsString() : "";

            if (method.startsWith("notifications/")) {
                // 通知没有 id，按 MCP 规范回 202 + 空体
                ex.sendResponseHeaders(202, -1);
                ex.close();
                return;
            }

            com.google.gson.JsonObject result = new com.google.gson.JsonObject();
            switch (method) {
                case "initialize" -> {
                    result.addProperty("protocolVersion", "2024-11-05");
                    var caps = new com.google.gson.JsonObject();
                    caps.add("tools", new com.google.gson.JsonObject());
                    result.add("capabilities", caps);
                    var info = new com.google.gson.JsonObject();
                    info.addProperty("name", "mc-dshmc");
                    info.addProperty("version", "1.0.0");
                    result.add("serverInfo", info);
                    result.addProperty("instructions",
                            "Minecraft 服务端假玩家 Sakura 的工具。坐标是世界坐标；goto 是异步走路，"
                                    + "status 看她在做什么；say 会在游戏里说话。");
                }
                case "ping" -> result.add("ok", com.google.gson.JsonNull.INSTANCE);
                case "tools/list" -> result.add("tools", toolsList());
                case "tools/call" -> {
                    var params = req.has("params") && req.get("params").isJsonObject()
                            ? req.getAsJsonObject("params") : new com.google.gson.JsonObject();
                    String name = params.has("name") ? params.get("name").getAsString() : "";
                    var args = params.has("arguments") && params.get("arguments").isJsonObject()
                            ? params.getAsJsonObject("arguments") : new com.google.gson.JsonObject();
                    String text;
                    boolean error = false;
                    try {
                        text = callTool(name, args);
                    } catch (Throwable t) {
                        text = "工具执行失败：" + t.getMessage();
                        error = true;
                    }
                    var content = new com.google.gson.JsonArray();
                    var part = new com.google.gson.JsonObject();
                    part.addProperty("type", "text");
                    part.addProperty("text", text);
                    content.add(part);
                    result.add("content", content);
                    result.addProperty("isError", error);
                }
                default -> {
                    var err = new com.google.gson.JsonObject();
                    err.addProperty("code", -32601);
                    err.addProperty("message", "method not found: " + method);
                    var out = new com.google.gson.JsonObject();
                    out.addProperty("jsonrpc", "2.0");
                    out.add("id", com.google.gson.JsonParser.parseString(id));
                    out.add("error", err);
                    send(ex, 200, out.toString());
                    return;
                }
            }
            var out = new com.google.gson.JsonObject();
            out.addProperty("jsonrpc", "2.0");
            out.add("id", com.google.gson.JsonParser.parseString(id));
            out.add("result", result);
            send(ex, 200, out.toString());
        } catch (Throwable t) {
            Log.warn("[MCP] 请求处理失败：" + t);
            var err = new com.google.gson.JsonObject();
            err.addProperty("code", -32700);
            err.addProperty("message", "parse error: " + t.getMessage());
            var out = new com.google.gson.JsonObject();
            out.addProperty("jsonrpc", "2.0");
            out.add("id", com.google.gson.JsonParser.parseString(id));
            out.add("error", err);
            send(ex, 200, out.toString());
        }
    }

    private static com.google.gson.JsonArray toolsList() {
        var tools = new com.google.gson.JsonArray();
        tools.add(tool("status", "看假玩家 Sakura 的当前状态（血量/位置/在做什么）",
                "{\"type\":\"object\",\"properties\":{}}"));
        tools.add(tool("say", "让 Sakura 在游戏里说一句话",
                "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"]}"));
        tools.add(tool("goto", "让 Sakura 走到世界坐标 (x,y,z)；异步，走的过程中可以用 status 看进度",
                "{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"integer\"},"
                        + "\"y\":{\"type\":\"integer\"},\"z\":{\"type\":\"integer\"}},"
                        + "\"required\":[\"x\",\"y\",\"z\"]}"));
        tools.add(tool("stop", "停止当前动作（走路/挖掘/拾取）", "{\"type\":\"object\",\"properties\":{}}"));
        tools.add(tool("memory", "K3 记忆摘要（家/死亡点/容器/资源点数量）",
                "{\"type\":\"object\",\"properties\":{}}"));
        tools.add(tool("chest_list", "列出 8 格内最近容器里的物品",
                "{\"type\":\"object\",\"properties\":{\"radius\":{\"type\":\"integer\",\"default\":8}}}"));
        return tools;
    }

    private static com.google.gson.JsonObject tool(String name, String desc, String schema) {
        var o = new com.google.gson.JsonObject();
        o.addProperty("name", name);
        o.addProperty("description", desc);
        o.add("inputSchema", com.google.gson.JsonParser.parseString(schema));
        return o;
    }

    private static String callTool(String name, com.google.gson.JsonObject args) throws Exception {
        // 先校验工具名（在投递前抛，外层 catch 会把它变成 isError=true）
        if (!java.util.Set.of("status", "say", "goto", "stop", "memory", "chest_list").contains(name)) {
            throw new IllegalArgumentException("未知工具：" + name);
        }
        var server = ServerEvents.server();
        if (server == null) throw new IllegalStateException("server not started");
        var future = new java.util.concurrent.CompletableFuture<String>();
        server.execute(() -> {
            try {
                var p = com.dshmc.server.FakePlayer.current();
                if (p == null && !"status".equals(name)) {
                    future.complete("假玩家不在线");
                    return;
                }
                String text = switch (name) {
                    case "status" -> ServerEvents.stateJson();
                    case "say" -> {
                        String t = args.has("text") ? args.get("text").getAsString() : "";
                        com.dshmc.server.ServerInteract.say(p, t);
                        yield "已说：" + t;
                    }
                    case "goto" -> {
                        int x = args.has("x") ? args.get("x").getAsInt() : p.getBlockX();
                        int y = args.has("y") ? args.get("y").getAsInt() : p.getBlockY();
                        int z = args.has("z") ? args.get("z").getAsInt() : p.getBlockZ();
                        boolean ok = com.dshmc.server.ServerActions.walkTo(p, x, y, z, 256, 30);
                        yield ok ? "开始走向 " + x + "," + y + "," + z : "找不到路";
                    }
                    case "stop" -> {
                        com.dshmc.server.ServerActions.stop(p);
                        yield "已停止";
                    }
                    case "memory" -> com.dshmc.brain.Memory.get().describe();
                    case "chest_list" -> {
                        int r = args.has("radius") ? args.get("radius").getAsInt() : 8;
                        var c = com.dshmc.server.ServerInteract.nearestContainer(p, r);
                        yield c == null ? "附近没有容器" : String.valueOf(
                                com.dshmc.server.ServerInteract.listContainer(p, c));
                    }
                    default -> throw new IllegalArgumentException("未知工具：" + name);
                };
                future.complete(text);
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        return future.get(8, java.util.concurrent.TimeUnit.SECONDS);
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
