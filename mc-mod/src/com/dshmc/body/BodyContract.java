package com.dshmc.body;

import com.dshmc.mlp.Json;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Body Contract v1 —— 决策脑与游戏身体之间的观察/动作/回执 schema。
 *
 * 和 JS 版 {@code mc-bot/contract/body-contract.mjs} 对齐（字段名逐字一致），
 * 但版本号升到 1：v0 是最小可用版；v1 把 {@code self.below/light/inWater/onGround}
 * 和 {@code world.dayTime/isNight/dimension/light} 写进必填，服务端假玩家与
 * 蜂群玩家共用同一份形状。
 *
 * 本文件**只依赖 JDK**（JSON 用 {@link Json}），所以可以在没有 Minecraft
 * classpath 的情况下单测；真正读世界的是 {@code ServerObservation}。
 *
 * 观察（body → 脑）：
 * <pre>
 * { body, self{ name, hp, food, pos[x,y,z], below, light, inWater, onGround },
 *   world{ dayTime, isNight, dimension, light }, inventory{item:count},
 *   entities[{id,type,name,pos,dist,hp}], chat[{from,text,timestamp}],
 *   capabilities[...], timestamp }
 * </pre>
 * 动作（脑 → body）：{@link Action}，动作见 {@link #ACTION_CAPABILITY}。
 * 回执（body → 脑）：{@link ActionResult} = {ok, effect, error, evidence}。
 */
public final class BodyContract {

    /** v1：字段与 mc-bot v0 对齐，required 集比 v0 多。 */
    public static final int VERSION = 1;

    public static final String EVENT_HELLO = "hello";
    public static final String EVENT_ACTION_REQUEST = "action_request";
    public static final String EVENT_ACTION_RESULT = "action_result";

    /** 动作 → 能力。前 10 个是 T3 明确要求的 Body Contract v1 动作，其余与 JS v0 兼容。 */
    public static final Map<String, String> ACTION_CAPABILITY;

    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("move_to", "move");
        m.put("follow_entity", "move");
        m.put("look_at", "look");
        m.put("attack_entity", "attack");
        m.put("break_block", "break");
        m.put("place_block", "place");
        m.put("use", "use");
        m.put("eat", "eat");
        m.put("say", "chat");
        m.put("stop", "move");
        // ---- 与 JS v0 兼容的别名/扩展（服务端不一定全部实现） ----
        m.put("use_item", "use");
        m.put("use_item_on_block", "use");
        m.put("flee", "move");
        m.put("jump", "move");
        m.put("hunt", "attack");
        m.put("gather", "break");
        m.put("sleep", "use");
        m.put("container", "container");
        m.put("craft", "craft");
        m.put("wait", "wait");
        m.put("task", "task");
        ACTION_CAPABILITY = java.util.Collections.unmodifiableMap(m);
    }

    /** JS v0 的默认能力表。 */
    public static final List<String> DEFAULT_CAPABILITIES = List.of(
            "move", "look", "attack", "break", "place", "use", "container", "craft",
            "chat", "wait", "eat", "sleep");

    /** 服务端假玩家实际支持的能力（比默认表多了 jump，少了 container/craft/sleep）。 */
    public static final List<String> SERVER_FAKE_CAPABILITIES = List.of(
            "move", "look", "attack", "break", "place", "use", "chat", "wait", "eat", "jump");

    /** 蜂群玩家支持的能力：底层控制（走/跳/打/用/说），不做容器与合成。 */
    public static final List<String> SWARM_CAPABILITIES = List.of(
            "move", "look", "attack", "use", "chat", "wait", "eat", "jump");

    private BodyContract() {
    }

    /* =============================== 观察 =============================== */

    /** self（必填 name/hp/food/pos，其余 v1 扩展）。 */
    public record Self(String name, double hp, double food, double[] pos,
                       String below, double light, boolean inWater, boolean onGround) {

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("hp", hp);
            m.put("food", food);
            m.put("pos", pos == null ? List.of() : List.of(pos[0], pos[1], pos[2]));
            m.put("below", below);
            m.put("light", light);
            m.put("inWater", inWater);
            m.put("onGround", onGround);
            return m;
        }
    }

    public record World(double dayTime, boolean isNight, String dimension, double light) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("dayTime", dayTime);
            m.put("isNight", isNight);
            m.put("dimension", dimension);
            m.put("light", light);
            return m;
        }
    }

    public record EntityView(int id, String type, String name, double[] pos, double dist, double hp) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("type", type);
            m.put("name", name);
            m.put("pos", pos == null ? List.of() : List.of(pos[0], pos[1], pos[2]));
            m.put("dist", dist);
            m.put("hp", hp);
            return m;
        }
    }

    public record ChatLine(String from, String text, long timestamp) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("from", from);
            m.put("text", text);
            m.put("timestamp", timestamp);
            return m;
        }
    }

    /** 一次观察。{@code body} 是身体标识（如 {@code server-fake:Sakura}）。 */
    public record Observation(String body, Self self, World world,
                              Map<String, Integer> inventory,
                              List<EntityView> entities, List<ChatLine> chat,
                              List<String> capabilities, long timestamp) {

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("body", body);
            m.put("self", self == null ? null : self.toMap());
            m.put("world", world == null ? null : world.toMap());
            m.put("inventory", inventory == null ? Map.of() : inventory);
            List<Object> ents = new ArrayList<>();
            if (entities != null) {
                for (EntityView e : entities) ents.add(e.toMap());
            }
            m.put("entities", ents);
            List<Object> lines = new ArrayList<>();
            if (chat != null) {
                for (ChatLine c : chat) lines.add(c.toMap());
            }
            m.put("chat", lines);
            m.put("capabilities", capabilities == null ? List.of() : capabilities);
            m.put("timestamp", timestamp);
            return m;
        }

        public String toJson() {
            return Json.stringify(toMap());
        }

        public List<String> validate() {
            return validateObservation(this);
        }
    }

    /** JS v0 的 validateObservation 规则 + v1 扩展字段。 */
    public static List<String> validateObservation(Observation o) {
        List<String> errors = new ArrayList<>();
        if (o == null) {
            errors.add("observation 不是对象");
            return errors;
        }
        if (o.body() == null || o.body().isBlank()) errors.add("缺少 body");
        if (o.self() == null) {
            errors.add("缺少 self");
        } else {
            Self s = o.self();
            if (s.name() == null || s.name().isBlank()) errors.add("self.name 缺失");
            if (Double.isNaN(s.hp())) errors.add("self.hp 缺失");
            if (Double.isNaN(s.food())) errors.add("self.food 缺失");
            if (s.pos() == null || s.pos().length != 3) {
                errors.add("self.pos 必须是 [x,y,z]");
            }
        }
        if (o.world() == null) errors.add("缺少 world");
        if (o.inventory() == null) errors.add("缺少 inventory");
        if (o.entities() == null) errors.add("entities 必须是数组");
        if (o.chat() == null) errors.add("chat 必须是数组");
        if (o.capabilities() == null) errors.add("capabilities 必须是数组");
        return errors;
    }

    /* =============================== 动作 =============================== */

    /**
     * 动作请求。{@code params} 的值来自 JSON 时是 Double/Boolean/String/Map/List。
     */
    public record Action(String requestId, String action, Map<String, Object> params, long timestamp) {

        public static Action make(String action, Map<String, Object> params) {
            return new Action(newRequestId(), action,
                    params == null ? new LinkedHashMap<>() : new LinkedHashMap<>(params),
                    System.currentTimeMillis());
        }

        /** 解析外部脑发来的 JSON；无法解析抛 IllegalArgumentException。 */
        public static Action parse(String json) {
            Map<String, Object> root = Json.parseObject(json);
            String action = Json.asString(root.get("action"), null);
            String requestId = Json.asString(root.get("request_id"), null);
            Map<String, Object> params = new LinkedHashMap<>(Json.asObject(root.get("params")));
            long ts = Json.asLong(root.get("timestamp"), System.currentTimeMillis());
            return new Action(requestId, action, params, ts);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("event", EVENT_ACTION_REQUEST);
            m.put("protocol_version", VERSION);
            m.put("request_id", requestId);
            m.put("action", action);
            m.put("params", params == null ? Map.of() : params);
            m.put("timestamp", timestamp);
            return m;
        }

        public String toJson() {
            return Json.stringify(toMap());
        }

        /** 同 JS validateAction：动作必须已知、params 必须是对象、部分动作有必填参数。 */
        public List<String> validate() {
            List<String> errors = new ArrayList<>();
            if (action == null || action.isBlank()) {
                errors.add("缺少 action");
            } else if (!isKnownAction(action)) {
                errors.add("未知 action: " + action);
            }
            if (params == null) errors.add("缺少 params");
            if ("move_to".equals(action)) {
                for (String k : new String[]{"x", "y", "z"}) {
                    if (!(params.get(k) instanceof Number)) {
                        errors.add("move_to.params." + k + " 必须是数字");
                    }
                }
            }
            if ("say".equals(action) && !(params.get("text") instanceof String)) {
                errors.add("say.params.text 必须是字符串");
            }
            return errors;
        }

        /* ---- 便捷取值 ---- */

        public double num(String key, double def) {
            Object v = params == null ? null : params.get(key);
            return Json.asDouble(v, def);
        }

        public int intParam(String key, int def) {
            Object v = params == null ? null : params.get(key);
            return Json.asInt(v, def);
        }

        public String str(String key, String def) {
            Object v = params == null ? null : params.get(key);
            return Json.asString(v, def);
        }

        public boolean has(String key) {
            return params != null && params.containsKey(key);
        }
    }

    /* =============================== 回执 =============================== */

    /** 动作回执：{@code ok/effect/error/evidence} 与 JS makeResult 一致。 */
    public record ActionResult(String requestId, boolean ok, String effect, String error,
                               Map<String, Object> evidence, long timestamp) {

        public static ActionResult success(String requestId, String effect, Map<String, Object> evidence) {
            return new ActionResult(requestId, true, effect == null ? "ok" : effect, null,
                    evidence == null ? Map.of() : evidence, System.currentTimeMillis());
        }

        public static ActionResult success(String requestId, String effect) {
            return success(requestId, effect, null);
        }

        public static ActionResult failure(String requestId, String error) {
            return new ActionResult(requestId, false, "failed", error,
                    Map.of(), System.currentTimeMillis());
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("event", EVENT_ACTION_RESULT);
            m.put("protocol_version", VERSION);
            m.put("request_id", requestId);
            m.put("ok", ok);
            m.put("effect", effect);
            m.put("error", error);
            m.put("evidence", evidence == null ? Map.of() : evidence);
            m.put("timestamp", timestamp);
            return m;
        }

        public String toJson() {
            return Json.stringify(toMap());
        }
    }

    /* =============================== 能力协商 =============================== */

    /** hello 事件（JS bodyHello 对齐）。 */
    public static Map<String, Object> hello(String body, String name, Collection<String> capabilities) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event", EVENT_HELLO);
        m.put("protocol_version", VERSION);
        m.put("body", body);
        m.put("self", Map.of("name", name == null ? "" : name));
        m.put("capabilities", capabilities == null ? DEFAULT_CAPABILITIES : List.copyOf(capabilities));
        m.put("timestamp", System.currentTimeMillis());
        return m;
    }

    public static String helloJson(String body, String name, Collection<String> capabilities) {
        return Json.stringify(hello(body, name, capabilities));
    }

    public static boolean isKnownAction(String action) {
        return action != null && ACTION_CAPABILITY.containsKey(action);
    }

    /** 动作需要的能力；未知动作返回 null。 */
    public static String capabilityOf(String action) {
        return action == null ? null : ACTION_CAPABILITY.get(action);
    }

    public static Set<String> knownActions() {
        return ACTION_CAPABILITY.keySet();
    }

    /** 同 JS supports(capabilities, action)。 */
    public static boolean supports(Collection<String> capabilities, String action) {
        String cap = capabilityOf(action);
        if (cap == null) return false;
        return capabilities != null && capabilities.contains(cap);
    }

    /** 服务端假玩家对某动作的实现情况（true = ServerFakeBody 有实现）。 */
    public static boolean serverFakeSupports(String action) {
        if (action == null) return false;
        return switch (action) {
            case "move_to", "follow_entity", "look_at", "attack_entity", "break_block",
                 "place_block", "use", "eat", "say", "stop" -> true;
            default -> false;
        };
    }

    /* =============================== 工具 =============================== */

    /** 位置数组。 */
    public static double[] pos(double x, double y, double z) {
        return new double[]{x, y, z};
    }

    /** 与 JS 一致的 request_id 形状：req-<毫秒>-<随机>。 */
    public static String newRequestId() {
        return "req-" + System.currentTimeMillis() + "-"
                + ThreadLocalRandom.current().nextInt(1_000_000);
    }

    /** 动作名规范化（大小写/空白）。 */
    public static String normalizeAction(String action) {
        return action == null ? null : action.trim().toLowerCase(Locale.ROOT);
    }
}
