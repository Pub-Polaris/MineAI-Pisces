import com.dshmc.mlp.Json;
import com.dshmc.mlp.MlpPolicy;
import com.dshmc.mlp.RawInputPolicy;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * MlpPolicy（纯 Java 前向）单测。
 *
 * 覆盖两代模型格式：
 *   · C# `tools/mlp-cs` 单 softmax 头（labels == 输出维度）
 *   · T2 `tools/mlp-gpu` raw-input 混合头（labels 12 个控制名，输出 20 维 + head 元数据）
 * 以及归一化边界、扁平权重、维度不一致报错、真实 model.json 的加载冒烟。
 */
public final class MlpPolicyTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        try {
            run();
        } catch (Throwable t) {
            fail++;
            System.out.println("    FAIL 未捕获异常：" + t);
            t.printStackTrace();
        } finally {
            System.out.println("MlpPolicy: " + pass + " passed / " + fail + " failed");
            if (fail > 0) System.exit(1);
        }
    }

    private static void run() throws Exception {
        csharpModel();
        flatWeights();
        constantFeature();
        invalidModels();
        mixedHeadModel();
        realModels();
        staticGate();
    }

    /* ------------------------------ MLP 开关 ------------------------------ */

    private static void staticGate() {
        t("MLP 默认开启", MlpPolicy.isEnabled(), "false");
        t("status=enabled", "enabled".equals(MlpPolicy.status()), MlpPolicy.status());
        MlpPolicy.setEnabled(false);
        t("setEnabled(false) 生效", !MlpPolicy.isEnabled(), "true");
        t("status=disabled", "disabled".equals(MlpPolicy.status()), MlpPolicy.status());
        MlpPolicy.enable();
        t("enable() 生效", MlpPolicy.isEnabled(), "false");
        MlpPolicy.disable();
        MlpPolicy.setEnabled(true);
        t("恢复默认开启", MlpPolicy.isEnabled(), "false");
    }

    /* ------------------------- C# 单 softmax 模型 ------------------------- */

    private static void csharpModel() {
        String json = """
                {"v":1,
                 "featureKeys":["hp","food"],
                 "labels":["A","B"],
                 "hidden":1,
                 "norm":{"min":[0,0],"max":[10,10]},
                 "W1":[[1,0]],"b1":[0],
                 "W2":[[1],[-1]],"b2":[0,0],
                 "metrics":{"samples":8000,"val":{"acc":0.79}}}
                """;
        MlpPolicy p = MlpPolicy.fromJson(json);
        t("C# 输入维度 2", p.inputDim() == 2, String.valueOf(p.inputDim()));
        t("C# 输出维度 2", p.outputDim() == 2, String.valueOf(p.outputDim()));
        t("C# 隐藏层 1", p.hidden() == 1, String.valueOf(p.hidden()));
        t("C# featureKeys", p.featureKeys().equals(java.util.List.of("hp", "food")),
                String.valueOf(p.featureKeys()));
        t("C# labels", p.labels().equals(java.util.List.of("A", "B")), String.valueOf(p.labels()));
        t("C# head 为 null", p.head() == null, String.valueOf(p.head()));
        t("C# metrics 保留", p.metrics().containsKey("samples"),
                String.valueOf(p.metrics().keySet()));

        double[] out = p.forward(new double[]{5, 5});
        t("C# 前向 A=0.5", Math.abs(out[0] - 0.5) < 1e-9, String.valueOf(out[0]));
        t("C# 前向 B=-0.5", Math.abs(out[1] + 0.5) < 1e-9, String.valueOf(out[1]));
        t("C# classify=A", "A".equals(p.classify(new double[]{5, 5})), p.classify(new double[]{5, 5}));
        t("C# argmax=-1 空", p.argmax(new double[0]) == -1, "argmax(empty)");

        java.util.Map<String, Double> feat = new java.util.LinkedHashMap<>();
        feat.put("hp", 5.0);
        t("featureVector 缺失按 0", p.featureVector(feat)[1] == 0.0,
                String.valueOf(p.featureVector(feat)[1]));
        feat.put("food", 7.0);
        feat.put("unknown", 99.0);
        double[] v = p.featureVector(feat);
        t("featureVector 按 featureKeys 取值", v[0] == 5.0 && v[1] == 7.0,
                v[0] + "/" + v[1]);

        double[] probs = MlpPolicy.softmax(p.forward(new double[]{5, 5}));
        t("softmax 和=1", Math.abs(probs[0] + probs[1] - 1.0) < 1e-9,
                String.valueOf(probs[0] + probs[1]));
        t("softmax 单调", probs[0] > probs[1], probs[0] + "/" + probs[1]);

        java.util.Map<String, Double> om = p.outputMap(p.forward(new double[]{5, 5}));
        t("outputMap 名字", om.containsKey("A") && om.containsKey("B"), String.valueOf(om.keySet()));
    }

    /* ----------------------------- 扁平权重 ----------------------------- */

    private static void flatWeights() {
        String json = """
                {"v":1,"featureKeys":["a","b"],"labels":["A","B"],"hidden":1,
                 "norm":{"min":[0,0],"max":[10,10]},
                 "W1":[1,0],"b1":[0],"W2":[1,-1],"b2":[0,0]}
                """;
        MlpPolicy p = MlpPolicy.fromJson(json);
        double[] out = p.forward(new double[]{5, 5});
        t("扁平 W1/W2 可加载", p.hidden() == 1 && p.outputDim() == 2,
                p.hidden() + "/" + p.outputDim());
        t("扁平权重前向一致", Math.abs(out[0] - 0.5) < 1e-9 && Math.abs(out[1] + 0.5) < 1e-9,
                out[0] + "/" + out[1]);
    }

    /* --------------------------- 归一化边界 --------------------------- */

    private static void constantFeature() {
        String json = """
                {"v":1,"featureKeys":["c"],"labels":["only"],"hidden":1,
                 "norm":{"min":[5],"max":[5]},
                 "W1":[[1]],"b1":[0],"W2":[[1]],"b2":[0]}
                """;
        MlpPolicy p = MlpPolicy.fromJson(json);
        double[] out = p.forward(new double[]{5});
        t("min==max 归一化为 0（不 NaN）", out.length == 1 && out[0] == 0.0
                && !Double.isNaN(out[0]), String.valueOf(out[0]));
        double[] out2 = p.forward(new double[]{999});
        t("常量特征任何输入都输出 0", out2[0] == 0.0, String.valueOf(out2[0]));
    }

    /* ----------------------------- 坏模型 ----------------------------- */

    private static void invalidModels() {
        t("缺 W1 报错", throwsOn("""
                {"v":1,"featureKeys":["a"],"labels":["A"],"hidden":1,
                 "norm":{"min":[0],"max":[1]},"b1":[0],"W2":[[1]],"b2":[0]}
                """), "no W1");
        t("维度不一致报错", throwsOn("""
                {"v":1,"featureKeys":["a","b"],"labels":["A"],"hidden":2,
                 "norm":{"min":[0,0],"max":[1,1]},
                 "W1":[[1],[1]],"b1":[0,0],"W2":[[1]],"b2":[0]}
                """), "W1 col 1 != d 2");
        t("labels 数量不一致报错", throwsOn("""
                {"v":1,"featureKeys":["a"],"labels":["A","B"],"hidden":1,
                 "norm":{"min":[0],"max":[1]},
                 "W1":[[1]],"b1":[0],"W2":[[1]],"b2":[0]}
                """), "labels 2 != c 1");
        t("坏 JSON 报错", throwsOn("{not json"), "bad json");
        t("输入维度不符报错", inputDimThrows(), "forward(dim mismatch)");
    }

    private static boolean throwsOn(String json) {
        try {
            MlpPolicy.fromJson(json);
            return false;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private static boolean inputDimThrows() {
        try {
            MlpPolicy p = MlpPolicy.fromJson("""
                    {"v":1,"featureKeys":["a"],"labels":["A"],"hidden":1,
                     "norm":{"min":[0],"max":[1]},"W1":[[1]],"b1":[0],
                     "W2":[[1]],"b2":[0]}
                    """);
            p.forward(new double[]{1, 2});
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    /* --------------------------- 混合头（raw-input） --------------------------- */

    private static final String HEAD_MODEL = """
            {"v":1,"kind":"raw-input-mlp","schema":"raw-input-v1",
             "featureKeys":["prev.forward","obs.hp"],
             "labels":["forward","back","left","right","jump","sprint","sneak","attack","use",
                       "yaw_delta","pitch_delta","hotbar"],
             "head":{"binary":["forward","back","left","right","jump","sprint","sneak","attack","use"],
                     "regression":[{"name":"yaw_delta","scale":10.0},
                                   {"name":"pitch_delta","scale":10.0}],
                     "hotbar":{"classes":9},
                     "offsets":{"binary":0,"regression":9,"hotbar":11},"outDim":20},
             "hidden":1,
             "norm":{"min":[0,0],"max":[1,20]},
             "W1":[[0,0]],"b1":[0],
             "W2":[[0],[0],[0],[0],[0],[0],[0],[0],[0],
                   [0],[0],
                   [0],[0],[0],[0],[0],[0],[0],[0],[0]],
             "b2":[1,0,0,0,0.5,-3,0,0.5,0.1,
                   0.05,2.0,
                   -1,0,5,-1,-1,-1,-1,-1,-1]}
            """;

    private static void mixedHeadModel() {
        MlpPolicy p = MlpPolicy.fromJson(HEAD_MODEL);
        t("混合头 outDim=20", p.outputDim() == 20, String.valueOf(p.outputDim()));
        t("混合头 labels=12", p.labels().size() == 12, String.valueOf(p.labels().size()));
        t("混合头 head 存在", p.head() != null, String.valueOf(p.head()));
        if (p.head() != null) {
            MlpPolicy.Head h = p.head();
            t("head.binary 9 个", h.binaryCount() == 9, String.valueOf(h.binaryCount()));
            t("head.regression=9", h.regressionOffset() == 9, String.valueOf(h.regressionOffset()));
            t("head.hotbar=11", h.hotbarOffset() == 11, String.valueOf(h.hotbarOffset()));
            t("head.scale=10", Math.abs(h.scale(0) - 10.0) < 1e-9, String.valueOf(h.scale(0)));
        }
        t("混合头是 control model", RawInputPolicy.isControlModel(p), "isControlModel=false");

        // 前向：hidden=0（W1 全 0）→ 输出 = b2，可精确断言解码
        double[] out = p.forward(new double[]{0, 18});
        t("混合头前向长度 20", out.length == 20, String.valueOf(out.length));
        RawInputPolicy ctl = new RawInputPolicy(p);
        RawInputPolicy.ControlState c = ctl.decideFromFeatures(java.util.Map.of("obs.hp", 18.0));
        t("head 二值：forward=true", c.forward(), c.describe());
        t("head 二值：back=false（=0 不算 true）", !c.back(), c.describe());
        t("head 二值：jump=true", c.jump(), c.describe());
        t("head 二值：sprint=false（负 logit）", !c.sprint(), c.describe());
        t("head 二值：attack=true", c.attack(), c.describe());
        t("head 二值：use=true（0.1>0）", c.use(), c.describe());
        t("head yaw=0.05*10=0.5", Math.abs(c.yawDelta() - 0.5f) < 1e-4, String.valueOf(c.yawDelta()));
        t("head pitch=2.0*10 被 clamp 到 20", Math.abs(c.pitchDelta() - 20f) < 1e-3,
                String.valueOf(c.pitchDelta()));
        t("head hotbar argmax=2", c.hotbar() == 2, String.valueOf(c.hotbar()));
        t("head 输入维度校验", dimsOf(p), p.inputDim() + "/" + p.outputDim());
    }

    private static boolean dimsOf(MlpPolicy p) {
        return p.inputDim() == 2 && p.outputDim() == 20;
    }

    /* ---------------------------- 真实模型冒烟 ---------------------------- */

    private static void realModels() {
        Path csharp = Path.of(".data", "mlp", "model.json");
        if (Files.isRegularFile(csharp)) {
            try {
                MlpPolicy p = MlpPolicy.load(csharp);
                t("真实 C# model.json 加载", p.inputDim() > 0 && p.outputDim() == p.labels().size(),
                        p.inputDim() + "/" + p.outputDim());
                double[] out = p.forward(new double[p.inputDim()]);
                t("真实 C# 前向有限", finite(out), java.util.Arrays.toString(out));
            } catch (Exception e) {
                t("真实 C# model.json 加载", false, e.toString());
            }
        } else {
            System.out.println("    （跳过 .data/mlp/model.json：不存在）");
        }

        Path raw = Path.of(".data", "mlp", "raw-model.json");
        if (Files.isRegularFile(raw)) {
            try {
                MlpPolicy p = MlpPolicy.load(raw);
                t("真实 raw-model.json 加载", p.inputDim() == 82 && p.outputDim() == 20,
                        p.inputDim() + "/" + p.outputDim());
                t("真实 raw-model 有 head", p.head() != null, String.valueOf(p.head()));
                t("真实 raw-model 是 control model", RawInputPolicy.isControlModel(p), "false");
                double[] out = p.forward(new double[p.inputDim()]);
                t("真实 raw-model 前向有限", finite(out), java.util.Arrays.toString(out));
                t("真实 raw-model metrics 有 device",
                        p.metrics().containsKey("device"), String.valueOf(p.metrics().keySet()));
            } catch (Exception e) {
                t("真实 raw-model.json 加载", false, e.toString());
            }
        } else {
            System.out.println("    （跳过 .data/mlp/raw-model.json：不存在）");
        }
    }

    private static boolean finite(double[] a) {
        for (double v : a) {
            if (Double.isNaN(v) || Double.isInfinite(v)) return false;
        }
        return true;
    }

    /* -------------------------------- 工具 -------------------------------- */

    private static void t(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
        } else {
            fail++;
            System.out.println("    FAIL " + name + "  (got " + detail + ")");
        }
    }

    private MlpPolicyTest() {
    }
}
