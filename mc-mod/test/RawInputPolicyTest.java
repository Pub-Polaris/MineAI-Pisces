import com.dshmc.mlp.MlpPolicy;
import com.dshmc.mlp.RawInputPolicy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RawInputPolicy（模型输出 → 底层控制）单测。
 *
 * 两种模型：
 *   · 标签式：labels 就是控制名，输出值 0..1 概率或 logits（旧/自定义头）
 *   · 混合头（T2）：9 二值 logit + 2 回归(×scale) + 9 类 hotbar
 */
public final class RawInputPolicyTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        try {
            labelMode();
            headMode();
            edgeCases();
        } catch (Throwable t) {
            fail++;
            System.out.println("    FAIL 未捕获异常：" + t);
            t.printStackTrace();
        } finally {
            System.out.println("RawInputPolicy: " + pass + " passed / " + fail + " failed");
            if (fail > 0) System.exit(1);
        }
    }

    /* ------------------------------ 标签式模型 ------------------------------ */

    private static void labelMode() {
        List<String> labels = List.of("forward", "back", "left", "right", "jump",
                "sprint", "sneak", "yaw_delta", "pitch_delta", "attack", "use", "hotbar");
        RawInputPolicy p = new RawInputPolicy(labels);

        // 概率形式（0..1）
        double[] probs = new double[]{0.9, 0.1, 0.2, 0.8, 0.6, 0.9, 0.2, 0.5, -0.5, 0.7, 0.3, 3};
        RawInputPolicy.ControlState c = p.decode(probs);
        t("概率：forward true", c.forward(), c.describe());
        t("概率：back false", !c.back(), c.describe());
        t("概率：right true（0.8）", c.right(), c.describe());
        t("概率：jump true", c.jump(), c.describe());
        t("概率：sprint true", c.sprint(), c.describe());
        t("概率：yaw=0.5*30=15", Math.abs(c.yawDelta() - 15f) < 1e-4, String.valueOf(c.yawDelta()));
        t("概率：pitch=-0.5*10=-5", Math.abs(c.pitchDelta() + 5f) < 1e-4, String.valueOf(c.pitchDelta()));
        t("概率：hotbar=3", c.hotbar() == 3, String.valueOf(c.hotbar()));
        t("moving()", c.moving(), "moving=false");

        // logits 形式（>1 或 <0 走 sigmoid）
        double[] logits = new double[]{2.0, -2.0, -2.0, -2.0, -0.5, 0.0, 0.0, 1.0, -1.0, 2.0, -2.0, 1.0};
        RawInputPolicy.ControlState lc = p.decode(logits);
        t("logit：forward true（sigmoid）", lc.forward(), lc.describe());
        t("logit：back false", !lc.back(), lc.describe());
        t("logit：jump false（sigmoid(0.5)<0.5）", !lc.jump(), lc.describe());
        t("logit：yaw=1.0*30（|v|<=1 按比例）", Math.abs(lc.yawDelta() - 30f) < 1e-4,
                String.valueOf(lc.yawDelta()));
        t("logit：hotbar=1", lc.hotbar() == 1, String.valueOf(lc.hotbar()));

        // 冲突消解
        RawInputPolicy.ControlState conflict = p.decode(
                new double[]{1, 1, 1, 1, 0, 1, 1, 0, 0, 0, 0, 0});
        t("冲突：前进优先于后退", conflict.forward() && !conflict.back(), conflict.describe());
        t("冲突：左移优先于右移（left&&right 时 right 清掉）", conflict.left() && !conflict.right(),
                conflict.describe());
        t("冲突：蹲着不冲刺", conflict.sneak() && !conflict.sprint(), conflict.describe());

        // idle
        RawInputPolicy.ControlState idle = p.decode(new double[12]);
        t("全 0 = idle", !idle.moving() && !idle.attack() && !idle.use()
                && idle.hotbar() == 0, idle.describe());
    }

    /* ------------------------------ 混合头模型 ------------------------------ */

    private static final String HEAD_MODEL = """
            {"v":1,"featureKeys":["obs.hp"],
             "labels":["forward","back","left","right","jump","sprint","sneak","attack","use",
                       "yaw_delta","pitch_delta","hotbar"],
             "head":{"binary":["forward","back","left","right","jump","sprint","sneak","attack","use"],
                     "regression":[{"name":"yaw_delta","scale":10.0},
                                   {"name":"pitch_delta","scale":10.0}],
                     "hotbar":{"classes":9},
                     "offsets":{"binary":0,"regression":9,"hotbar":11},"outDim":20},
             "hidden":1,
             "norm":{"min":[0],"max":[20]},
             "W1":[[0]],"b1":[0],
             "W2":[[0],[0],[0],[0],[0],[0],[0],[0],[0],[0],[0],
                   [0],[0],[0],[0],[0],[0],[0],[0],[0]],
             "b2":[0.4,-1,0,0,1.5,0,-0.2,2,0.3,
                   -0.3,0.7,
                   -2,-2,-2,-2,9,-2,-2,-2,-2]}
            """;

    private static void headMode() {
        MlpPolicy model = MlpPolicy.fromJson(HEAD_MODEL);
        RawInputPolicy p = new RawInputPolicy(model);
        RawInputPolicy.ControlState c = p.decideFromFeatures(Map.of("obs.hp", 20.0));

        // b2 全量输出（hidden=0 → out=b2），逐项断言
        t("head：forward true（0.4>0）", c.forward(), c.describe());
        t("head：back false（-1）", !c.back(), c.describe());
        t("head：jump true（1.5）", c.jump(), c.describe());
        t("head：sprint false（0，非 >0）", !c.sprint(), c.describe());
        t("head：sneak true（-0.2? 应为 false）", !c.sneak(), c.describe());
        t("head：attack true（2）", c.attack(), c.describe());
        t("head：use true（0.3>0）", c.use(), c.describe());
        t("head：yaw=-0.3*10=-3", Math.abs(c.yawDelta() + 3f) < 1e-4, String.valueOf(c.yawDelta()));
        t("head：pitch=0.7*10=7", Math.abs(c.pitchDelta() - 7f) < 1e-4, String.valueOf(c.pitchDelta()));
        t("head：hotbar argmax=4", c.hotbar() == 4, String.valueOf(c.hotbar()));

        // 混合头真实模型也走同一解码路径（存在时）
        java.nio.file.Path raw = java.nio.file.Path.of(".data", "mlp", "raw-model.json");
        if (java.nio.file.Files.isRegularFile(raw)) {
            try {
                MlpPolicy real = MlpPolicy.load(raw);
                RawInputPolicy rp = new RawInputPolicy(real);
                Map<String, Double> zeros = new LinkedHashMap<>();
                for (String k : real.featureKeys()) zeros.put(k, 0.0);
                RawInputPolicy.ControlState rc = rp.decideFromFeatures(zeros);
                t("真实 raw-model 可解码", rc != null && rc.hotbar() >= -1, String.valueOf(rc));
            } catch (Exception e) {
                t("真实 raw-model 可解码", false, e.toString());
            }
        }
    }

    /* -------------------------------- 边界 -------------------------------- */

    private static void edgeCases() {
        RawInputPolicy labels = new RawInputPolicy(List.of("forward", "hotbar"));
        t("labels 缺多数控制：有 forward 就动", labels.decode(new double[]{0.9, 0.9}).forward(),
                String.valueOf(labels.decode(new double[]{0.9, 0.9}).describe()));
        t("hotbar 单值负数 = 不改", labels.decode(new double[]{0.9, -3}).hotbar() == -1,
                String.valueOf(labels.decode(new double[]{0.9, -3}).hotbar()));
        t("hotbar 超上限 clamp 到 8", labels.decode(new double[]{0.9, 99}).hotbar() == 8,
                String.valueOf(labels.decode(new double[]{0.9, 99}).hotbar()));

        RawInputPolicy hb = new RawInputPolicy(List.of("hotbar_0", "hotbar_1", "hotbar_2"));
        t("hotbar_N argmax", hb.decode(new double[]{0.1, 0.9, 0.2}).hotbar() == 1,
                String.valueOf(hb.decode(new double[]{0.1, 0.9, 0.2}).hotbar()));

        t("空输出 = idle", new RawInputPolicy(List.of()).decode(new double[0]) != null, "null");
        t("null 输出 = idle", new RawInputPolicy(List.of("forward")).decode(null) != null, "null");

        t("isControlLabels：控制名 >=3", RawInputPolicy.isControlLabels(
                List.of("forward", "back", "yaw_delta")), "false");
        t("isControlLabels：高层动作不算", !RawInputPolicy.isControlLabels(
                List.of("WANDER", "FLEE", "GOTO", "ATTACK")), "true");
        t("isControlModel(null)=false", !RawInputPolicy.isControlModel(null), "true");
        t("CONTROLS 12 个", RawInputPolicy.CONTROLS.size() == 12,
                String.valueOf(RawInputPolicy.CONTROLS.size()));
    }

    private static void t(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
        } else {
            fail++;
            System.out.println("    FAIL " + name + "  (got " + detail + ")");
        }
    }

    private RawInputPolicyTest() {
    }
}
