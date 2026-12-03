import com.dshmc.body.BodyContract;
import com.dshmc.mlp.Json;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Body Contract v1 单测：观察/动作/回执/capabilities 的形状与校验。
 *
 * 和 `mc-bot/contract/body-contract.mjs` 对齐：v0 的必填字段全部保留，
 * v1 额外要求 self.below/light/inWater/onGround 与 world.dayTime/isNight/dimension/light。
 */
public final class BodyContractTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        try {
            constants();
            observation();
            actions();
            results();
            capabilities();
        } catch (Throwable t) {
            fail++;
            System.out.println("    FAIL 未捕获异常：" + t);
            t.printStackTrace();
        } finally {
            System.out.println("BodyContract: " + pass + " passed / " + fail + " failed");
            if (fail > 0) System.exit(1);
        }
    }

    /* -------------------------------- 常量 -------------------------------- */

    private static void constants() {
        t("协议版本 = 1", BodyContract.VERSION == 1, String.valueOf(BodyContract.VERSION));
        t("默认能力含 move/look/attack",
                BodyContract.DEFAULT_CAPABILITIES.containsAll(List.of("move", "look", "attack")),
                String.valueOf(BodyContract.DEFAULT_CAPABILITIES));
        t("服务端假玩家能力含 eat/say", BodyContract.SERVER_FAKE_CAPABILITIES.contains("eat")
                && BodyContract.SERVER_FAKE_CAPABILITIES.contains("chat"),
                String.valueOf(BodyContract.SERVER_FAKE_CAPABILITIES));

        // T3 要求的 10 个动作必须都在
        for (String a : new String[]{"move_to", "follow_entity", "look_at", "attack_entity",
                "break_block", "place_block", "use", "eat", "say", "stop"}) {
            t("动作已知：" + a, BodyContract.isKnownAction(a), "未知");
            t("服务端实现：" + a, BodyContract.serverFakeSupports(a), "未实现");
        }
        // 能力映射与 JS 契约一致
        t("move_to → move", "move".equals(BodyContract.capabilityOf("move_to")),
                BodyContract.capabilityOf("move_to"));
        t("attack_entity → attack", "attack".equals(BodyContract.capabilityOf("attack_entity")),
                BodyContract.capabilityOf("attack_entity"));
        t("break_block → break", "break".equals(BodyContract.capabilityOf("break_block")),
                BodyContract.capabilityOf("break_block"));
        t("place_block → place", "place".equals(BodyContract.capabilityOf("place_block")),
                BodyContract.capabilityOf("place_block"));
        t("say → chat", "chat".equals(BodyContract.capabilityOf("say")),
                BodyContract.capabilityOf("say"));
        t("use → use", "use".equals(BodyContract.capabilityOf("use")),
                BodyContract.capabilityOf("use"));
        t("JS v0 的 use_item 也认识", BodyContract.isKnownAction("use_item"), "未知");
        t("未知动作不认识", !BodyContract.isKnownAction("teleport_moon"), "认识");
    }

    /* -------------------------------- 观察 -------------------------------- */

    private static void observation() {
        BodyContract.Self self = new BodyContract.Self("Sakura", 18.5, 17,
                BodyContract.pos(1.5, 64, -3.5), "grass_block", 12, false, true);
        BodyContract.World world = new BodyContract.World(6000, false,
                "minecraft:overworld", 15);
        Map<String, Integer> inv = new LinkedHashMap<>();
        inv.put("bread", 3);
        inv.put("oak_log", 8);
        List<BodyContract.EntityView> entities = List.of(
                new BodyContract.EntityView(42, "zombie", "Zombie",
                        BodyContract.pos(4, 64, 1), 5.5, 20),
                new BodyContract.EntityView(43, "player", "Tester",
                        BodyContract.pos(-2, 64, 0), 3.2, 20));
        List<BodyContract.ChatLine> chat = List.of(
                new BodyContract.ChatLine("Tester", "在吗？", 1733300000000L));
        BodyContract.Observation o = new BodyContract.Observation(
                "server-fake:Sakura", self, world, inv, entities, chat,
                BodyContract.SERVER_FAKE_CAPABILITIES, 1733300000123L);

        t("观察 validate 无错", o.validate().isEmpty(), String.valueOf(o.validate()));

        Map<String, Object> m = o.toMap();
        t("body 字段", "server-fake:Sakura".equals(m.get("body")), String.valueOf(m.get("body")));
        t("self 必填 name/hp/food/pos",
                m.get("self") instanceof Map<?, ?> s && s.get("name").equals("Sakura")
                        && s.containsKey("pos") && s.containsKey("hp") && s.containsKey("food"),
                String.valueOf(m.get("self")));
        t("self v1 扩展字段", self.toMap().containsKey("below")
                && self.toMap().containsKey("light")
                && self.toMap().containsKey("inWater")
                && self.toMap().containsKey("onGround"), String.valueOf(self.toMap().keySet()));
        t("world 字段", world.toMap().containsKey("dayTime") && world.toMap().containsKey("isNight")
                && world.toMap().containsKey("dimension") && world.toMap().containsKey("light"),
                String.valueOf(world.toMap().keySet()));
        t("inventory 是对象", m.get("inventory") instanceof Map<?, ?>, "not map");
        t("entities 是数组", m.get("entities") instanceof List, "not list");
        t("chat 是数组", m.get("chat") instanceof List, "not list");
        t("capabilities 是数组", m.get("capabilities") instanceof List, "not list");

        // JSON 往返（观察只要求序列化，不要求反序列化）
        String json = o.toJson();
        Map<String, Object> parsed = Json.parseObject(json);
        t("观察 JSON 可解析", parsed.containsKey("self") && parsed.containsKey("world"), json);
        t("JSON 中文/问号不坏", json.contains("在吗"), json);

        // 必填缺失 → 报错
        BodyContract.Observation bad = new BodyContract.Observation("", null, null, null,
                null, null, null, 0);
        List<String> errs = bad.validate();
        t("缺 body 报错", errs.stream().anyMatch(e -> e.contains("body")), String.valueOf(errs));
        t("缺 self 报错", errs.stream().anyMatch(e -> e.contains("self")), String.valueOf(errs));
        t("缺 world 报错", errs.stream().anyMatch(e -> e.contains("world")), String.valueOf(errs));
        t("缺 inventory 报错", errs.stream().anyMatch(e -> e.contains("inventory")), String.valueOf(errs));
        t("缺 entities 报错", errs.stream().anyMatch(e -> e.contains("entities")), String.valueOf(errs));
        t("缺 chat 报错", errs.stream().anyMatch(e -> e.contains("chat")), String.valueOf(errs));
        t("缺 capabilities 报错", errs.stream().anyMatch(e -> e.contains("capabilities")), String.valueOf(errs));

        BodyContract.Self badPos = new BodyContract.Self("X", 20, 20,
                new double[]{1, 2}, "air", 0, false, true);
        t("pos 长度不是 3 报错", BodyContract.validateObservation(
                        new BodyContract.Observation("b", badPos, world, Map.of(),
                                List.of(), List.of(), List.of(), 0))
                        .stream().anyMatch(e -> e.contains("pos")), "no pos error");
        t("null 观察报错", !BodyContract.validateObservation(null).isEmpty(), "empty");
    }

    /* -------------------------------- 动作 -------------------------------- */

    private static void actions() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("x", 10.0);
        params.put("y", 64.0);
        params.put("z", -3.0);
        BodyContract.Action a = BodyContract.Action.make("move_to", params);
        t("make 有 request_id", a.requestId() != null && a.requestId().startsWith("req-"),
                String.valueOf(a.requestId()));
        t("move_to validate 通过", a.validate().isEmpty(), String.valueOf(a.validate()));
        t("num 取值", a.num("x", 0) == 10.0, String.valueOf(a.num("x", 0)));
        t("intParam 默认值", a.intParam("maxNodes", 400) == 400,
                String.valueOf(a.intParam("maxNodes", 400)));

        Map<String, Object> m = a.toMap();
        t("动作 event", "action_request".equals(m.get("event")), String.valueOf(m.get("event")));
        t("动作 protocol_version", ((Number) m.get("protocol_version")).intValue() == 1,
                String.valueOf(m.get("protocol_version")));
        t("动作 params 是对象", m.get("params") instanceof Map, "not map");

        // JSON 往返
        String json = a.toJson();
        BodyContract.Action back = BodyContract.Action.parse(json);
        t("动作 JSON 往返", back.action().equals("move_to") && back.requestId().equals(a.requestId())
                && back.num("x", -1) == 10.0, json);
        t("往返后 validate", back.validate().isEmpty(), String.valueOf(back.validate()));

        // 非法
        t("未知动作报错", !BodyContract.Action.make("fly_to_moon", Map.of()).validate().isEmpty(),
                "no error");
        Map<String, Object> missing = new LinkedHashMap<>();
        missing.put("x", 1.0);
        List<String> errs = BodyContract.Action.make("move_to", missing).validate();
        t("move_to 缺 y/z 报错", errs.size() == 2, String.valueOf(errs));
        t("say 缺 text 报错", !BodyContract.Action.make("say", Map.of()).validate().isEmpty(),
                "no error");
        t("say 有 text 通过", BodyContract.Action.make("say", Map.of("text", "hi"))
                .validate().isEmpty(), "error");
        t("stop 无参数通过", BodyContract.Action.make("stop", Map.of()).validate().isEmpty(), "error");
        t("坏 JSON 抛异常", parseThrows("{oops"), "no throw");
        t("未知字段不影响（多余参数允许）", BodyContract.Action.make("stop",
                Map.of("whatever", 1)).validate().isEmpty(), "error");
    }

    private static boolean parseThrows(String json) {
        try {
            BodyContract.Action.parse(json);
            return false;
        } catch (RuntimeException e) {
            return true;
        }
    }

    /* -------------------------------- 回执 -------------------------------- */

    private static void results() {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("block", "grass_block");
        BodyContract.ActionResult ok = BodyContract.ActionResult.success("req-1", "broken", ev);
        t("成功回执 ok", ok.ok(), "false");
        t("成功回执 effect", "broken".equals(ok.effect()), ok.effect());
        t("成功回执 error 为空", ok.error() == null, String.valueOf(ok.error()));
        Map<String, Object> m = ok.toMap();
        t("回执 event", "action_result".equals(m.get("event")), String.valueOf(m.get("event")));
        t("回执 evidence", m.get("evidence") instanceof Map, "not map");
        t("回执 request_id", "req-1".equals(m.get("request_id")), String.valueOf(m.get("request_id")));

        BodyContract.ActionResult bad = BodyContract.ActionResult.failure("req-2", "no-path");
        t("失败回执 ok=false", !bad.ok(), "true");
        t("失败回执 error", "no-path".equals(bad.error()), bad.error());
        t("失败回执 effect=failed", "failed".equals(bad.effect()), bad.effect());

        String json = ok.toJson();
        Map<String, Object> parsed = Json.parseObject(json);
        t("回执 JSON 字段", parsed.containsKey("ok") && parsed.containsKey("effect")
                && parsed.containsKey("error") && parsed.containsKey("evidence"), json);
        t("回执 timestamp 非 0", ok.timestamp() > 0, String.valueOf(ok.timestamp()));
    }

    /* ----------------------------- capability 协商 ----------------------------- */

    private static void capabilities() {
        t("capabilities 含 move 支持 move_to",
                BodyContract.supports(List.of("move", "look"), "move_to"), "false");
        t("capabilities 不支持 attack_entity 时拒绝",
                !BodyContract.supports(List.of("move"), "attack_entity"), "true");
        t("未知动作一律不支持", !BodyContract.supports(BodyContract.DEFAULT_CAPABILITIES, "x"), "true");
        t("null capabilities 安全", !BodyContract.supports(null, "move_to"), "true");

        Map<String, Object> hello = BodyContract.hello("server-fake:Sakura", "Sakura",
                BodyContract.SERVER_FAKE_CAPABILITIES);
        t("hello event", "hello".equals(hello.get("event")), String.valueOf(hello.get("event")));
        t("hello body", "server-fake:Sakura".equals(hello.get("body")), String.valueOf(hello.get("body")));
        t("hello self.name", hello.get("self") instanceof Map<?, ?> s
                && "Sakura".equals(s.get("name")), String.valueOf(hello.get("self")));
        t("hello capabilities", hello.get("capabilities") instanceof List, "not list");
        String json = BodyContract.helloJson("b", "n", BodyContract.DEFAULT_CAPABILITIES);
        t("hello JSON 可解析", Json.parseObject(json).containsKey("capabilities"), json);

        // JS 契约里的别名动作也应映射
        t("use_item → use 能力", "use".equals(BodyContract.capabilityOf("use_item")),
                BodyContract.capabilityOf("use_item"));
        t("flee → move 能力", "move".equals(BodyContract.capabilityOf("flee")),
                BodyContract.capabilityOf("flee"));
        t("hunt → attack 能力", "attack".equals(BodyContract.capabilityOf("hunt")),
                BodyContract.capabilityOf("hunt"));
    }

    private static void t(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
        } else {
            fail++;
            System.out.println("    FAIL " + name + "  (got " + detail + ")");
        }
    }

    private BodyContractTest() {
    }
}
