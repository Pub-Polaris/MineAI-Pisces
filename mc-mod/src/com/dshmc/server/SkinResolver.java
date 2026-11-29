package com.dshmc.server;

import com.dshmc.bridge.Log;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 皮肤解析 —— 从 authlib-injector 皮肤站（LittleSkin 等）拿真实皮肤。
 *
 * 为什么需要它：
 *   假玩家的 GameProfile 是离线拼的，没有 `textures` 属性 → 玩家看到的是默认皮肤。
 *   而皮肤**不是靠 UUID 查的**，是靠 profile 的 properties：
 *     properties["textures"] = base64({"textures":{"SKIN":{"url":"http://textures.minecraft.net/texture/..."}}})
 *   客户端只读这个属性来画。所以只要把正确的 textures 塞进去，皮肤就对了。
 *
 * 两步（和 Minecraft 的 Yggdrasil 协议一致）：
 *   ① POST <root>/api/profiles/minecraft  body: ["角色名"]
 *      → [{"id":"<真实UUID>","name":"<角色名>"}]
 *   ② GET  <root>/sessionserver/session/minecraft/profile/<UUID>
 *      → {"properties":[{"name":"textures","value":"<base64>"}]}
 *
 * 缓存：<gameDir>/dshmc/skins/<名字>.json
 *   皮肤几乎不变，每次启动都打两次网络请求既慢又容易被限流。
 *   缓存 24 小时；过期了才重新拉，拉失败就用旧的。
 *
 * 配置：默认 LittleSkin；用 -Ddshmc.skinServer=<url> 覆盖。
 */
public final class SkinResolver {

    /** 默认皮肤站（authlib-injector 的 yggdrasil 根） */
    private static final String DEFAULT_ROOT = "https://littleskin.cn/api/yggdrasil";
    /** 缓存有效期 */
    private static final long TTL_MS = 24L * 3600 * 1000;

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private SkinResolver() {}

    public static String root() {
        String v = System.getProperty("dshmc.skinServer");
        return (v == null || v.isBlank()) ? DEFAULT_ROOT : v.trim().replaceAll("/+$", "");
    }

    public static Path cacheDir() {
        return net.neoforged.fml.loading.FMLPaths.GAMEDIR.get().resolve("dshmc").resolve("skins");
    }

    /**
     * **只看缓存**，绝不联网、绝不阻塞。
     *
     * 生成假玩家时先用它 —— 有缓存就用缓存皮肤，没有就先用离线外观，
     * 皮肤的联网解析交给 {@link #resolve} 异步做，拉回再补。
     */
    public static GameProfile cachedOrOffline(String name, UUID fallbackUuid) {
        try {
            Optional<GameProfile> cached = fromCache(name);
            if (cached.isPresent()) return cached.get();
        } catch (Throwable ignored) {
        }
        return new GameProfile(fallbackUuid, name);
    }

    /**
     * 解析一个带皮肤的 profile。
     * 全程异步（要发 HTTP），失败返回空 —— 调用方退回离线外观。
     */
    public static CompletableFuture<Optional<GameProfile>> resolve(String name, UUID fallbackUuid) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                // 缓存优先
                Optional<GameProfile> cached = fromCache(name);
                if (cached.isPresent()) {
                    Log.info("皮肤：缓存命中 " + name);
                    return cached;
                }
                Optional<GameProfile> fetched = fetch(name);
                if (fetched.isPresent()) {
                    saveCache(name, fetched.get());
                    Log.info("皮肤：已从 " + root() + " 拉到 " + name + " 的 textures");
                } else {
                    Log.info("皮肤：没拉到 " + name + "（可能没有这个角色，或皮肤站不通）");
                }
                return fetched;
            } catch (Throwable t) {
                Log.warn("皮肤解析失败 " + name + "：" + t);
                return Optional.empty();
            }
        });
    }

    /* ------------------------------------------------------- 网络 --- */

    private static Optional<GameProfile> fetch(String name) {
        String r = root();
        try {
            // ① 名字 -> UUID
            String body = "[\"" + name.replace("\"", "") + "\"]";
            HttpRequest req = HttpRequest.newBuilder(URI.create(r + "/api/profiles/minecraft"))
                    .timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            String text = send(req);
            JsonElement el = JsonParser.parseString(text);
            if (!el.isJsonArray() || el.getAsJsonArray().isEmpty()) return Optional.empty();
            JsonObject first = el.getAsJsonArray().get(0).getAsJsonObject();
            String uuidStr = first.get("id").getAsString();
            String realName = first.has("name") ? first.get("name").getAsString() : name;
            UUID uuid = uuidOf(uuidStr);

            // ② UUID -> profile（含 textures）
            // 🔴 必须带 unsigned=false —— 否则皮肤站不返回 signature，
            //    客户端验不过签名会**悄悄退回默认皮肤**（显示成 Alex/Steve，没有任何报错）。
            HttpRequest req2 = HttpRequest.newBuilder(
                            URI.create(r + "/sessionserver/session/minecraft/profile/"
                                    + uuidStr.replace("-", "") + "?unsigned=false"))
                    .timeout(Duration.ofSeconds(8))
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            String text2 = send(req2);
            if (text2 == null || text2.isBlank()) return Optional.empty();
            JsonObject prof = JsonParser.parseString(text2).getAsJsonObject();

            GameProfile gp = new GameProfile(uuid, realName);
            if (prof.has("properties")) {
                for (JsonElement pe : prof.getAsJsonArray("properties")) {
                    JsonObject p = pe.getAsJsonObject();
                    if (!p.has("name") || !p.has("value")) continue;
                    String key = p.get("name").getAsString();
                    String val = p.get("value").getAsString();
                    if (p.has("signature")) {
                        gp.getProperties().put(key, new com.mojang.authlib.properties.Property(
                                key, val, p.get("signature").getAsString()));
                    } else {
                        gp.getProperties().put(key, new com.mojang.authlib.properties.Property(key, val));
                    }
                }
            }
            return gp.getProperties().containsKey("textures") ? Optional.of(gp) : Optional.empty();
        } catch (Throwable t) {
            Log.warn("皮肤请求失败 " + name + "：" + t);
            return Optional.empty();
        }
    }

    private static String send(HttpRequest req) throws Exception {
        HttpResponse<String> r = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (r.statusCode() / 100 != 2) {
            throw new IllegalStateException("HTTP " + r.statusCode() + " " + r.body());
        }
        return r.body();
    }

    /* ------------------------------------------------------- 缓存 --- */

    private static Path fileOf(String name) {
        // 名字里可能有非法字符，简单清洗
        String safe = name.replaceAll("[^A-Za-z0-9_\\-]", "_");
        return cacheDir().resolve(safe + ".json");
    }

    private static Optional<GameProfile> fromCache(String name) {
        try {
            Path f = fileOf(name);
            if (!Files.exists(f)) return Optional.empty();
            if (System.currentTimeMillis() - Files.getLastModifiedTime(f).toMillis() > TTL_MS) {
                return Optional.empty();
            }
            JsonObject o = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject();
            UUID uuid = uuidOf(o.get("uuid").getAsString());
            GameProfile gp = new GameProfile(uuid, o.get("name").getAsString());
            for (JsonElement pe : o.getAsJsonArray("properties")) {
                JsonObject p = pe.getAsJsonObject();
                String key = p.get("name").getAsString();
                String val = p.get("value").getAsString();
                if (p.has("signature")) {
                    gp.getProperties().put(key, new com.mojang.authlib.properties.Property(
                            key, val, p.get("signature").getAsString()));
                } else {
                    gp.getProperties().put(key, new com.mojang.authlib.properties.Property(key, val));
                }
            }
            return gp.getProperties().containsKey("textures") ? Optional.of(gp) : Optional.empty();
        } catch (Throwable t) {
            return Optional.empty();
        }
    }

    private static void saveCache(String name, GameProfile gp) {
        try {
            JsonObject o = new JsonObject();
            o.addProperty("uuid", gp.getId().toString());
            o.addProperty("name", gp.getName());
            JsonArray arr = new JsonArray();
            for (var entry : gp.getProperties().entries()) {
                JsonObject p = new JsonObject();
                p.addProperty("name", entry.getKey());
                p.addProperty("value", entry.getValue().value());
                if (entry.getValue().hasSignature()) {
                    p.addProperty("signature", entry.getValue().signature());
                }
                arr.add(p);
            }
            o.add("properties", arr);
            Files.createDirectories(cacheDir());
            Files.writeString(fileOf(name), o.toString(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            Log.warn("皮肤缓存写不进去：" + t);
        }
    }

    /** base64 里的皮肤地址（调试用：确认拿到的图是哪张） */
    public static String describeSkin(GameProfile gp) {
        try {
            var prop = gp.getProperties().get("textures");
            if (prop == null || prop.isEmpty()) return "无皮肤";
            String val = prop.iterator().next().value();
            String json = new String(Base64.getDecoder().decode(val), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            var tex = o.getAsJsonObject("textures");
            if (tex == null || !tex.has("SKIN")) return "有 textures 但没有 SKIN";
            return tex.getAsJsonObject("SKIN").get("url").getAsString();
        } catch (Throwable t) {
            return "解析失败：" + t;
        }
    }

    /** LittleSkin 的 uuid 是不带横杠的 32 位十六进制 */
    public static UUID uuidOf(String s) {
        String h = s.replace("-", "").trim();
        if (h.length() == 32) {
            return new UUID(
                    Long.parseUnsignedLong(h.substring(0, 16), 16),
                    Long.parseUnsignedLong(h.substring(16), 16));
        }
        return UUID.fromString(s);
    }
}
