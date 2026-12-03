package com.dshmc.body;

import com.dshmc.bridge.Log;
import com.dshmc.server.FakePlayer;
import com.dshmc.server.ServerActions;
import com.dshmc.server.ServerInteract;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 单 Sakura 的 Body Contract 实现 —— 包住现有 {@link FakePlayer} 与
 * {@link ServerActions}/{@link ServerInteract}，让"决策脑"只看见观察/动作/回执。
 *
 * 🔴 这是**单例身体**：ServerActions 是静态状态机，只服务当前这一个假玩家。
 *    蜂群玩家（N 个）不能用它，见 {@code com.dshmc.swarm}。
 *
 * 实现范围（v1）：move_to / follow_entity / look_at / attack_entity /
 * break_block / place_block / use / eat / say / stop。其余动作回执
 * {@code error="unsupported"}，方便上层降级。
 */
public final class ServerFakeBody implements BodyAdapter {

    private static final ServerFakeBody INSTANCE = new ServerFakeBody();

    public static ServerFakeBody get() {
        return INSTANCE;
    }

    private ServerFakeBody() {
    }

    /* -------------------------------- 基本 -------------------------------- */

    private static ServerPlayer player() {
        ServerPlayer p = FakePlayer.current();
        return p == null || p.isRemoved() ? null : p;
    }

    @Override
    public String bodyName() {
        ServerPlayer p = player();
        return p == null ? "server-fake" : "server-fake:" + p.getGameProfile().getName();
    }

    @Override
    public List<String> capabilities() {
        return BodyContract.SERVER_FAKE_CAPABILITIES;
    }

    @Override
    public BodyContract.Observation observe() {
        ServerPlayer p = player();
        if (p == null) return null;
        return ServerObservation.read(p, bodyName(), capabilities());
    }

    /** 直接拿 JSON（命令/菜单/调试用）。身体不在场返回 "null"。 */
    public String observeJson() {
        BodyContract.Observation o = observe();
        return o == null ? "null" : o.toJson();
    }

    /* -------------------------------- 动作 -------------------------------- */

    @Override
    public BodyContract.ActionResult act(BodyContract.Action action) {
        if (action == null) return BodyContract.ActionResult.failure(null, "action 为 null");
        String req = action.requestId();
        List<String> errors = action.validate();
        if (!errors.isEmpty()) {
            return BodyContract.ActionResult.failure(req, String.join("；", errors));
        }
        ServerPlayer p = player();
        if (p == null) return BodyContract.ActionResult.failure(req, "no-body");

        String act = BodyContract.normalizeAction(action.action());
        try {
            return switch (act) {
                case "move_to" -> moveTo(p, req, action);
                case "follow_entity" -> followEntity(p, req, action);
                case "look_at" -> lookAt(p, req, action);
                case "attack_entity" -> attackEntity(p, req, action);
                case "break_block" -> breakBlock(p, req, action);
                case "place_block" -> placeBlock(p, req, action);
                case "use" -> use(p, req, action);
                case "eat" -> eat(p, req);
                case "say" -> say(p, req, action);
                case "stop" -> stop(p, req);
                case "wait" -> BodyContract.ActionResult.success(req, "waiting");
                default -> BodyContract.ActionResult.failure(req, "unsupported: " + act);
            };
        } catch (Throwable t) {
            Log.warn("[BODY] 动作 " + act + " 异常：" + t);
            return BodyContract.ActionResult.failure(req, t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /** 解析外部 JSON 动作并执行，返回回执 JSON。 */
    public String actJson(String requestJson) {
        try {
            return act(BodyContract.Action.parse(requestJson)).toJson();
        } catch (Throwable t) {
            return BodyContract.ActionResult.failure(null, "bad-json: " + t.getMessage()).toJson();
        }
    }

    /* ------------------------------ 各动作实现 ------------------------------ */

    private static BodyContract.ActionResult moveTo(ServerPlayer p, String req, BodyContract.Action a) {
        int x = (int) Math.floor(a.num("x", p.getX()));
        int y = (int) Math.floor(a.num("y", p.getY()));
        int z = (int) Math.floor(a.num("z", p.getZ()));
        int maxNodes = a.intParam("maxNodes", 400);
        boolean ok = ServerActions.walkTo(p, x, y, z, maxNodes);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("target", List.of(x, y, z));
        ev.put("remaining", ServerActions.remaining());
        return ok
                ? BodyContract.ActionResult.success(req, "moving", ev)
                : BodyContract.ActionResult.failure(req, "no-path");
    }

    private static BodyContract.ActionResult followEntity(ServerPlayer p, String req, BodyContract.Action a) {
        Entity target = findEntity(p, a);
        if (target == null) return BodyContract.ActionResult.failure(req, "entity-not-found");
        BlockPos pos = target.blockPosition();
        boolean ok = ServerActions.walkTo(p, pos.getX(), pos.getY(), pos.getZ(), 400);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("entity", target.getName().getString());
        ev.put("entityId", target.getId());
        ev.put("dist", Math.sqrt(target.distanceToSqr(p)));
        ev.put("target", List.of(pos.getX(), pos.getY(), pos.getZ()));
        return ok
                ? BodyContract.ActionResult.success(req, "following", ev)
                : BodyContract.ActionResult.failure(req, "no-path");
    }

    private static BodyContract.ActionResult lookAt(ServerPlayer p, String req, BodyContract.Action a) {
        if (a.has("x") || a.has("y") || a.has("z")) {
            double x = a.num("x", p.getX());
            double y = a.num("y", p.getEyeY());
            double z = a.num("z", p.getZ());
            p.lookAt(EntityAnchorArgument.Anchor.EYES, new Vec3(x, y, z));
            ServerActions.holdLook(p, p.getYRot(), p.getXRot(), 500);
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("at", List.of(x, y, z));
            return BodyContract.ActionResult.success(req, "looking", ev);
        }
        Entity target = findEntity(p, a);
        if (target == null) return BodyContract.ActionResult.failure(req, "entity-not-found");
        p.lookAt(EntityAnchorArgument.Anchor.EYES, target.getEyePosition());
        ServerActions.holdLook(p, p.getYRot(), p.getXRot(), 500);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("entity", target.getName().getString());
        ev.put("entityId", target.getId());
        return BodyContract.ActionResult.success(req, "looking", ev);
    }

    private static BodyContract.ActionResult attackEntity(ServerPlayer p, String req, BodyContract.Action a) {
        Entity target = findEntity(p, a);
        if (target == null) return BodyContract.ActionResult.failure(req, "entity-not-found");
        double dist = Math.sqrt(target.distanceToSqr(p));
        if (dist > 4.5) {
            // 够不着：先走两步，回执 failed 但带"正在接近"的证据，脑下一轮再打
            BlockPos pos = target.blockPosition();
            boolean walked = ServerActions.walkTo(p, pos.getX(), pos.getY(), pos.getZ(), 200);
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("entity", target.getName().getString());
            ev.put("dist", dist);
            ev.put("walking", walked);
            return new BodyContract.ActionResult(req, false, "approaching", "too-far",
                    ev, System.currentTimeMillis());
        }
        boolean ok = ServerActions.attack(p, target);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("entity", target.getName().getString());
        ev.put("entityId", target.getId());
        ev.put("dist", dist);
        ev.put("hpAfter", target instanceof LivingEntity le ? le.getHealth() : -1);
        return ok
                ? BodyContract.ActionResult.success(req, "attacked", ev)
                : BodyContract.ActionResult.failure(req, "attack-failed");
    }

    private static BodyContract.ActionResult breakBlock(ServerPlayer p, String req, BodyContract.Action a) {
        BlockPos pos = blockPos(a);
        if (pos == null) return BodyContract.ActionResult.failure(req, "missing-block-pos");
        String id = ServerObservation.idAt(p.level(), pos);
        boolean ok = ServerActions.dig(p, pos);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("block", id);
        ev.put("pos", List.of(pos.getX(), pos.getY(), pos.getZ()));
        return ok
                ? BodyContract.ActionResult.success(req, "broken", ev)
                : BodyContract.ActionResult.failure(req, "break-failed");
    }

    private static BodyContract.ActionResult placeBlock(ServerPlayer p, String req, BodyContract.Action a) {
        BlockPos pos = blockPos(a);
        if (pos == null) return BodyContract.ActionResult.failure(req, "missing-block-pos");
        Direction face = face(a.str("face", "up"));
        boolean ok = ServerActions.place(p, pos, face);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("pos", List.of(pos.getX(), pos.getY(), pos.getZ()));
        ev.put("face", face.getName());
        ev.put("mainHand", p.getMainHandItem().isEmpty() ? "empty" : p.getMainHandItem().getHoverName().getString());
        return ok
                ? BodyContract.ActionResult.success(req, "placed", ev)
                : BodyContract.ActionResult.failure(req, "place-failed");
    }

    private static BodyContract.ActionResult use(ServerPlayer p, String req, BodyContract.Action a) {
        BlockPos pos = blockPos(a);
        Map<String, Object> ev = new LinkedHashMap<>();
        if (pos != null) {
            Direction face = face(a.str("face", "up"));
            boolean emptyHand = com.dshmc.mlp.Json.asBool(a.params().get("emptyHand"), false);
            boolean ok = emptyHand
                    ? ServerInteract.useBlockEmptyHand(p, pos, face)
                    : ServerInteract.useBlock(p, pos, face);
            ev.put("pos", List.of(pos.getX(), pos.getY(), pos.getZ()));
            ev.put("face", face.getName());
            ev.put("block", ServerObservation.idAt(p.level(), pos));
            return ok
                    ? BodyContract.ActionResult.success(req, "used", ev)
                    : BodyContract.ActionResult.failure(req, "use-block-failed");
        }
        boolean ok = ServerActions.use(p);
        ev.put("mainHand", p.getMainHandItem().isEmpty() ? "empty" : p.getMainHandItem().getHoverName().getString());
        return ok
                ? BodyContract.ActionResult.success(req, "used", ev)
                : BodyContract.ActionResult.failure(req, "use-failed");
    }

    /** 吃东西（和 BrainRunner.eatSomething 同口径：先熟食后生食，正在吃就不重开）。 */
    private static BodyContract.ActionResult eat(ServerPlayer p, String req) {
        if (p.isUsingItem()) {
            return BodyContract.ActionResult.success(req, "eating");
        }
        var inv = p.getInventory();
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack st = inv.getItem(i);
                if (st.isEmpty() || st.getFoodProperties(null) == null) continue;
                String foodId = BuiltInRegistries.ITEM.getKey(st.getItem()).getPath();
                boolean cooked = foodId.startsWith("cooked_") || foodId.equals("baked_potato")
                        || foodId.equals("bread") || foodId.equals("golden_apple");
                if (pass == 0 && !cooked) continue;
                if (pass == 1 && cooked) continue;
                if (i < 9) {
                    inv.selected = i;
                } else {
                    // 和快捷栏当前格交换（不能直接覆盖，否则丢掉手上物品）
                    ItemStack prev = inv.getItem(inv.selected);
                    inv.setItem(inv.selected, st);
                    inv.setItem(i, prev);
                }
                boolean ok = ServerActions.use(p);
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("food", foodId);
                ev.put("slot", i < 9 ? i : inv.selected);
                return ok
                        ? BodyContract.ActionResult.success(req, "eating", ev)
                        : BodyContract.ActionResult.failure(req, "eat-failed");
            }
        }
        return BodyContract.ActionResult.failure(req, "no-food");
    }

    private static BodyContract.ActionResult say(ServerPlayer p, String req, BodyContract.Action a) {
        String text = a.str("text", null);
        if (text == null || text.isBlank()) return BodyContract.ActionResult.failure(req, "text-empty");
        boolean ok = ServerInteract.say(p, text);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("text", text);
        return ok
                ? BodyContract.ActionResult.success(req, "said", ev)
                : BodyContract.ActionResult.failure(req, "say-failed");
    }

    private static BodyContract.ActionResult stop(ServerPlayer p, String req) {
        ServerActions.stop(p);
        ServerActions.stopApproach();
        p.zza = 0f;
        p.xxa = 0f;
        p.setSprinting(false);
        return BodyContract.ActionResult.success(req, "stopped");
    }

    /* -------------------------------- 工具 -------------------------------- */

    private static BlockPos blockPos(BodyContract.Action a) {
        if (!(a.has("x") && a.has("y") && a.has("z"))) return null;
        return new BlockPos((int) Math.floor(a.num("x", 0)),
                (int) Math.floor(a.num("y", 0)),
                (int) Math.floor(a.num("z", 0)));
    }

    private static Direction face(String name) {
        if (name == null || name.isBlank()) return Direction.UP;
        try {
            return Direction.valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return Direction.UP;
        }
    }

    /** 按 id / name / entity / target / 类型名 找一个实体（24 格内）。 */
    private static Entity findEntity(ServerPlayer p, BodyContract.Action a) {
        int id = a.intParam("id", Integer.MIN_VALUE);
        String name = firstString(a, "name", "entity", "target");
        double radius = a.num("radius", 24.0);
        List<Entity> list = ((ServerLevel) p.level())
                .getEntities(p, p.getBoundingBox().inflate(radius), e -> e != p && e.isAlive());
        if (id != Integer.MIN_VALUE) {
            for (Entity e : list) {
                if (e.getId() == id) return e;
            }
        }
        if (name != null && !name.isBlank()) {
            String needle = name.trim().toLowerCase(Locale.ROOT);
            for (Entity e : list) {
                String custom = e.getName().getString().toLowerCase(Locale.ROOT);
                String type = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath();
                String profile = e instanceof ServerPlayer sp
                        ? sp.getGameProfile().getName().toLowerCase(Locale.ROOT) : "";
                if (custom.equals(needle) || type.equals(needle) || profile.equals(needle)) {
                    return e;
                }
            }
        }
        return null;
    }

    private static String firstString(BodyContract.Action a, String... keys) {
        for (String k : keys) {
            String v = a.str(k, null);
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }
}
