package com.dshmc.mlp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 原始输入策略：把 MLP 的输出解码成**底层控制**。
 *
 * T2（tools/mlp-gpu）训练的是"原始输入 → 底层控制"的回归/分类混合头。没有
 * 统一框架，所以这里把约定写死并做防御性解码：
 *
 * <pre>
 * 输出标签（顺序不限，按名字取）：
 *   forward back left right jump sprint sneak  布尔（>0.5；值为 logits 时先 sigmoid）
 *   yaw_delta pitch_delta                      连续；|v|<=1 视为比例，乘以 maxYaw/maxPitch；
 *                                              绝对值 >2 视为已经是角度（度），直接 clamp
 *   attack use                                 布尔
 *   hotbar                                     单值 = 槽位 0..8（四舍五入，<0 表示不改）
 *   或 hotbar_0 .. hotbar_8                    → argmax 选槽位
 * </pre>
 *
 * 输出层不做激活，原始值原样进来；本类负责判断"0..1 概率"还是"logit"。
 *
 * 也支持 labels 是高层动作（WANDER/FLEE/GOTO/ATTACK/HUNT/EAT 等）的旧模型：
 * {@link #isControlModel(MlpPolicy)} 返回 false，由 swarm 层走高层动作映射，
 * 本类不参与。
 */
public final class RawInputPolicy {

    /** 底层控制标签（T2 训练器导出的输出名）。 */
    public static final List<String> CONTROLS = List.of(
            "forward", "back", "left", "right", "jump", "sprint", "sneak",
            "yaw_delta", "pitch_delta", "attack", "use", "hotbar");

    /** 一次决策产出的底层控制（下一个决策前的 1~2 秒内持续生效）。 */
    public record ControlState(boolean forward, boolean back, boolean left, boolean right,
                               boolean jump, boolean sprint, boolean sneak,
                               float yawDelta, float pitchDelta,
                               boolean attack, boolean use, int hotbar) {

        public static ControlState idle() {
            return new ControlState(false, false, false, false, false, false, false,
                    0f, 0f, false, false, -1);
        }

        public boolean moving() {
            return forward || back || left || right;
        }

        /** 日志/指标用的一行描述。 */
        public String describe() {
            StringBuilder sb = new StringBuilder();
            if (forward) sb.append("F");
            if (back) sb.append("B");
            if (left) sb.append("L");
            if (right) sb.append("R");
            if (jump) sb.append("J");
            if (sprint) sb.append("S");
            if (sneak) sb.append("N");
            if (attack) sb.append("A");
            if (use) sb.append("U");
            if (yawDelta != 0f || pitchDelta != 0f) {
                sb.append(sb.length() > 0 ? "," : "")
                        .append(String.format(Locale.ROOT, "yaw=%.1f,pitch=%.1f", yawDelta, pitchDelta));
            }
            if (hotbar >= 0) sb.append(sb.length() > 0 ? "," : "").append("hotbar=").append(hotbar);
            return sb.length() == 0 ? "idle" : sb.toString();
        }
    }

    private final MlpPolicy policy;
    private final List<String> labels;
    /** 混合头元数据（tools/mlp-gpu 的 raw-input 模型）；标签式模型为 null。 */
    private final MlpPolicy.Head head;
    private final float maxYawDelta;
    private final float maxPitchDelta;

    /** 直接用模型的 labels 与 head。 */
    public RawInputPolicy(MlpPolicy policy) {
        this(policy, policy.labels(), policy.head(), 30f, 10f);
    }

    /** 只给标签表（解码测试 / 自定义头用）。 */
    public RawInputPolicy(List<String> labels) {
        this(null, labels, null, 30f, 10f);
    }

    public RawInputPolicy(MlpPolicy policy, List<String> labels, float maxYawDelta, float maxPitchDelta) {
        this(policy, labels, policy == null ? null : policy.head(), maxYawDelta, maxPitchDelta);
    }

    public RawInputPolicy(MlpPolicy policy, List<String> labels, MlpPolicy.Head head,
                          float maxYawDelta, float maxPitchDelta) {
        this.policy = policy;
        this.labels = List.copyOf(labels);
        this.head = head;
        this.maxYawDelta = maxYawDelta > 0 ? maxYawDelta : 30f;
        this.maxPitchDelta = maxPitchDelta > 0 ? maxPitchDelta : 10f;
    }

    /* -------------------------------- 判定 -------------------------------- */

    /** labels 是否包含足够多的底层控制名（>=3 个）。 */
    public static boolean isControlLabels(List<String> labels) {
        int hit = 0;
        for (String raw : labels) {
            String l = raw.toLowerCase(Locale.ROOT);
            if (CONTROLS.contains(l) || l.startsWith("hotbar_")) hit++;
        }
        return hit >= 3;
    }

    public static boolean isControlModel(MlpPolicy policy) {
        if (policy == null) return false;
        if (policy.head() != null) return true;   // tools/mlp-gpu 的混合头模型
        return isControlLabels(policy.labels());
    }

    /* -------------------------------- 推理 -------------------------------- */

    /** 特征 → 前向 → 解码。没有模型时返回 idle。 */
    public ControlState decideFromFeatures(Map<String, ? extends Number> features) {
        if (policy == null) return ControlState.idle();
        return decode(policy.forward(policy.featureVector(features)));
    }

    /** 原始输入向量（长度 = 模型输入维度）→ 前向 → 解码。 */
    public ControlState decideFromRaw(double[] rawFeatures) {
        if (policy == null) return ControlState.idle();
        return decode(policy.forward(rawFeatures));
    }

    /** 模型输出向量 → 底层控制。 */
    public ControlState decode(double[] outputs) {
        if (outputs == null || outputs.length == 0) return ControlState.idle();
        if (head != null) return decodeHead(outputs, head);

        boolean forward = bool(outputs, "forward");
        boolean back = bool(outputs, "back");
        boolean left = bool(outputs, "left");
        boolean right = bool(outputs, "right");
        boolean jump = bool(outputs, "jump");
        boolean sprint = bool(outputs, "sprint");
        boolean sneak = bool(outputs, "sneak");
        boolean attack = bool(outputs, "attack");
        boolean use = bool(outputs, "use");
        float yaw = delta(outputs, "yaw_delta", maxYawDelta);
        float pitch = delta(outputs, "pitch_delta", maxPitchDelta);
        int hotbar = hotbar(outputs);

        // 互斥/冲突消解：前进优先于后退、右移优先于左移；蹲着不冲刺
        if (forward && back) back = false;
        if (left && right) right = false;
        if (sneak && sprint) sprint = false;
        if (!(forward || back || left || right)) sprint = false;

        return new ControlState(forward, back, left, right, jump, sprint, sneak,
                yaw, pitch, attack, use, hotbar);
    }

    /* ------------------------------ 混合头解码 ------------------------------ */

    /**
     * tools/mlp-gpu 的 20 维混合头（README §4）：
     *   out[0:9]  二值 sigmoid → >0 为 true
     *   out[9:11] 回归 ×scale → yaw/pitch 增量（度）
     *   out[11:20] argmax → hotbar 槽位
     */
    private ControlState decodeHead(double[] outputs, MlpPolicy.Head h) {
        boolean forward = false, back = false, left = false, right = false;
        boolean jump = false, sprint = false, sneak = false, attack = false, use = false;
        for (int k = 0; k < h.binaryCount(); k++) {
            int idx = h.binaryOffset() + k;
            if (idx >= outputs.length) break;
            boolean on = outputs[idx] > 0;   // 导出约定：训练时 sigmoid，导出的是 logit
            switch (h.binaryNames().get(k).toLowerCase(Locale.ROOT)) {
                case "forward" -> forward = on;
                case "back" -> back = on;
                case "left" -> left = on;
                case "right" -> right = on;
                case "jump" -> jump = on;
                case "sprint" -> sprint = on;
                case "sneak" -> sneak = on;
                case "attack" -> attack = on;
                case "use" -> use = on;
                default -> {
                    // 未来新增控制头：忽略而不是报错
                }
            }
        }
        float yaw = 0f;
        float pitch = 0f;
        for (int k = 0; k < h.regressionCount(); k++) {
            int idx = h.regressionOffset() + k;
            if (idx >= outputs.length) break;
            double deg = outputs[idx] * h.scale(k);
            String name = h.regressionNames().get(k).toLowerCase(Locale.ROOT);
            if (name.contains("yaw")) {
                yaw = (float) clamp(deg, -maxYawDelta * 2.0, maxYawDelta * 2.0);
            } else if (name.contains("pitch")) {
                pitch = (float) clamp(deg, -maxPitchDelta * 2.0, maxPitchDelta * 2.0);
            }
        }
        int hotbar = -1;
        if (h.hotbarClasses() > 0) {
            int best = -1;
            double bestV = Double.NEGATIVE_INFINITY;
            for (int k = 0; k < h.hotbarClasses(); k++) {
                int idx = h.hotbarOffset() + k;
                if (idx >= outputs.length) break;
                if (outputs[idx] > bestV) {
                    bestV = outputs[idx];
                    best = k;
                }
            }
            if (best >= 0) hotbar = clampSlot(best);
        }
        if (forward && back) back = false;
        if (left && right) right = false;
        if (sneak && sprint) sprint = false;
        if (!(forward || back || left || right)) sprint = false;
        return new ControlState(forward, back, left, right, jump, sprint, sneak,
                yaw, pitch, attack, use, hotbar);
    }

    /* -------------------------------- 解码细节 -------------------------------- */

    private int indexOf(String name) {
        for (int k = 0; k < labels.size(); k++) {
            if (labels.get(k).equalsIgnoreCase(name)) return k;
        }
        return -1;
    }

    /** 取输出值；缺失或 NaN 返回 def。 */
    private double get(double[] outputs, String name, double def) {
        int idx = indexOf(name);
        if (idx < 0 || idx >= outputs.length) return def;
        double v = outputs[idx];
        return Double.isNaN(v) || Double.isInfinite(v) ? def : v;
    }

    private boolean bool(double[] outputs, String name) {
        double v = get(outputs, name, Double.NaN);
        if (Double.isNaN(v)) return false;
        // 0..1 当概率；其他范围当 logit
        double p = (v >= 0.0 && v <= 1.0) ? v : sigmoid(v);
        return p > 0.5;
    }

    private float delta(double[] outputs, String name, float maxDelta) {
        double v = get(outputs, name, 0.0);
        if (Double.isNaN(v) || v == 0.0) return 0f;
        double deg;
        if (Math.abs(v) <= 1.0) {
            deg = v * maxDelta;              // 归一化比例
        } else if (Math.abs(v) <= 2.0) {
            deg = Math.tanh(v) * maxDelta;   // 略超 1 的压缩值
        } else {
            deg = v;                          // 已经是角度
        }
        return (float) clamp(deg, -maxDelta * 2.0, maxDelta * 2.0);
    }

    private int hotbar(double[] outputs) {
        int best = -1;
        double bestV = Double.NEGATIVE_INFINITY;
        for (int k = 0; k < labels.size(); k++) {
            String l = labels.get(k).toLowerCase(Locale.ROOT);
            if (!l.startsWith("hotbar_")) continue;
            if (k >= outputs.length) continue;
            double v = outputs[k];
            if (Double.isNaN(v)) continue;
            if (v > bestV) {
                bestV = v;
                try {
                    best = Integer.parseInt(l.substring("hotbar_".length()));
                } catch (NumberFormatException ignored) {
                    best = -1;
                }
            }
        }
        if (best >= 0) return clampSlot(best);

        double v = get(outputs, "hotbar", Double.NaN);
        if (Double.isNaN(v) || v < 0) return -1;
        return clampSlot((int) Math.round(v));
    }

    private static int clampSlot(int slot) {
        if (slot < 0) return -1;
        if (slot > 8) return 8;
        return slot;
    }

    private static double sigmoid(double x) {
        if (x >= 0) {
            double e = Math.exp(-x);
            return 1.0 / (1.0 + e);
        }
        double e = Math.exp(x);
        return e / (1.0 + e);
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /* -------------------------------- 访问器 -------------------------------- */

    public MlpPolicy policy() {
        return policy;
    }

    /** 混合头（标签式模型为 null）。 */
    public MlpPolicy.Head head() {
        return head;
    }

    public List<String> labels() {
        return labels;
    }

    public float maxYawDelta() {
        return maxYawDelta;
    }

    public float maxPitchDelta() {
        return maxPitchDelta;
    }

    /**
     * 服务端能提供的原始输入特征名（文档用；模型 featureKeys 优先）。
     * swarm 层构造特征时按这份清单 + {@code Feature.toMap()} 的键一起填。
     */
    public static List<String> expectedFeatureKeys() {
        List<String> l = new ArrayList<>();
        l.addAll(List.of(
                "hp", "food", "y", "x", "z", "yaw", "pitch", "yawDelta", "pitchDelta",
                "velX", "velY", "velZ", "onGround", "inWater", "sprinting", "sneaking",
                "light", "dayTime", "isNight", "hostileDist", "playerDist", "idleSecs",
                "attackCooldown", "selectedSlot", "nearbyEntities"));
        for (String c : CONTROLS) l.add("prev_" + c);
        return l;
    }

    /** 训练器导出标签的推荐顺序（不是强制；解码按名字）。 */
    public static Map<String, String> labelHints() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("forward", "布尔：向前");
        m.put("back", "布尔：向后");
        m.put("left", "布尔：左移");
        m.put("right", "布尔：右移");
        m.put("jump", "布尔：跳");
        m.put("sprint", "布尔：冲刺");
        m.put("sneak", "布尔：潜行");
        m.put("yaw_delta", "连续：转向（比例或角度）");
        m.put("pitch_delta", "连续：俯仰（比例或角度）");
        m.put("attack", "布尔：攻击");
        m.put("use", "布尔：使用/右键");
        m.put("hotbar", "整数：快捷栏 0..8，或 hotbar_0..hotbar_8 分类头");
        return m;
    }
}
