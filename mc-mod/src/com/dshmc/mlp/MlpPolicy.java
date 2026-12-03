package com.dshmc.mlp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 纯 Java 的 MLP 前向推理（读 model.json，不依赖 Minecraft / Gson）。
 *
 * 模型格式（schema v1，C# `tools/mlp-cs` 与 `tools/mlp-gpu/train.py` 都按这个导出）：
 * <pre>
 * {
 *   "v": 1,
 *   "featureKeys": ["hp", "food", ...],      // 输入维度 D，名字 → 特征
 *   "labels": ["WANDER", ...],               // 输出维度 C，名字 → 类别/控制
 *   "hidden": 32,                            // 隐藏层宽 H（缺省时由 W1 行数推断）
 *   "norm": {"min": [...D], "max": [...D]},  // 逐特征 min-max 归一化
 *   "W1": [[...D], ...H], "b1": [...H],      // 隐藏层（ReLU）
 *   "W2": [[...H], ...C], "b2": [...C],      // 输出层（线性 logits / 回归值）
 *   "metrics": {...}                         // 可选，原样保留
 * }
 * </pre>
 *
 * 兼容：
 *   · W1/W2 也接受**扁平数组**（长度 = 行×列），按行展开；
 *   · featureKeys/labels 缺失时用 f0../out0.. 占位；
 *   · norm 缺失时退化为 [0,1]；
 *   · 键名别名：features/featureNames/inputs、outputs/labelNames。
 *
 * 输出层**不做激活**：分类模型拿到的是 logits（argmax/softmax 用），
 * 回归模型拿到的是原始值；具体怎么解码由 {@link RawInputPolicy} 负责。
 */
public final class MlpPolicy {

    /** 模型 schema 版本（model.json 的 v；缺省按 1 处理）。 */
    public static final int SCHEMA_VERSION = 1;

    /**
     * 全局 MLP 开关：`/dshmc mlp on|off` 用（T4 的菜单通过反射调用这里的
     * static setEnabled/status）。关掉后 swarm 决策回退启发式，但不卸载模型。
     */
    private static volatile boolean enabled = true;

    public static void setEnabled(boolean on) {
        enabled = on;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void enable() {
        enabled = true;
    }

    public static void disable() {
        enabled = false;
    }

    /** 简短状态串（`/dshmc mlp status`）。 */
    public static String status() {
        return enabled ? "enabled" : "disabled";
    }

    private final int version;
    private final List<String> featureKeys;
    private final List<String> labels;
    private final int hidden;
    private final double[] min;
    private final double[] max;
    private final double[][] w1;
    private final double[] b1;
    private final double[][] w2;
    private final double[] b2;
    /** 输出维度（= W2 行数 / b2 长度）。混合头模型里比 labels 多。 */
    private final int outDim;
    private final Map<String, Object> metrics;
    /** 混合头元数据（工具集训练器导出的 raw-input 模型才有；C# 单 softmax 模型为 null）。 */
    private final Head head;

    private MlpPolicy(int version, List<String> featureKeys, List<String> labels,
                      int hidden, int outDim, double[] min, double[] max,
                      double[][] w1, double[] b1, double[][] w2, double[] b2,
                      Map<String, Object> metrics, Head head) {
        this.version = version;
        this.featureKeys = Collections.unmodifiableList(new ArrayList<>(featureKeys));
        this.labels = Collections.unmodifiableList(new ArrayList<>(labels));
        this.hidden = hidden;
        this.outDim = outDim;
        this.min = min;
        this.max = max;
        this.w1 = w1;
        this.b1 = b1;
        this.w2 = w2;
        this.b2 = b2;
        this.head = head;
        this.metrics = metrics == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metrics));
    }

    /**
     * 混合头元数据（tools/mlp-gpu 的 raw-input 模型）。
     *
     * out[offsets.binary + k] 是第 k 个二值控制的 logit（>0 为 true）；
     * out[offsets.regression + k] × scale 是 yaw/pitch 增量（度）；
     * out[offsets.hotbar .. + classes) argmax 是快捷栏槽位。
     */
    public record Head(int binaryOffset, List<String> binaryNames,
                       int regressionOffset, List<String> regressionNames,
                       List<Double> regressionScales,
                       int hotbarOffset, int hotbarClasses, int outDim) {

        public int binaryCount() {
            return binaryNames.size();
        }

        public int regressionCount() {
            return regressionNames.size();
        }

        public double scale(int index) {
            if (index < 0 || index >= regressionScales.size()) return 1.0;
            Double s = regressionScales.get(index);
            return s == null ? 1.0 : s;
        }
    }

    /* -------------------------------- 加载 -------------------------------- */

    /** 从文件读取并解析 model.json。文件不存在/格式错误抛 IOException。 */
    public static MlpPolicy load(Path path) throws IOException {
        if (path == null) throw new IOException("model.json 路径为 null");
        if (!Files.isRegularFile(path)) {
            throw new IOException("model.json 不存在：" + path);
        }
        String text = Files.readString(path, StandardCharsets.UTF_8);
        try {
            return fromJson(text);
        } catch (RuntimeException e) {
            throw new IOException("model.json 解析失败（" + path + "）：" + e.getMessage(), e);
        }
    }

    /** 从字符串解析（单测/内嵌模型用）。失败抛 IllegalArgumentException。 */
    public static MlpPolicy fromJson(String json) {
        Map<String, Object> root = Json.parseObject(json);

        int version = Json.asInt(root.get("v"), SCHEMA_VERSION);

        List<String> featureKeys = firstStringList(root,
                "featureKeys", "features", "featureNames", "inputs");
        List<String> labels = firstStringList(root, "labels", "outputs", "labelNames");

        Map<String, Object> norm = Json.asObject(root.get("norm"));
        Object minObj = norm.isEmpty() ? root.get("min") : norm.get("min");
        Object maxObj = norm.isEmpty() ? root.get("max") : norm.get("max");

        int hidden = Json.asInt(root.get("hidden"), 0);
        double[][] w1 = matrix(root.get("W1"));
        double[] b1 = doubles(root.get("b1"));
        double[][] w2 = matrix(root.get("W2"));
        double[] b2 = doubles(root.get("b2"));

        if (w1.length == 0) throw new IllegalArgumentException("model.json 缺少 W1");
        if (w2.length == 0) throw new IllegalArgumentException("model.json 缺少 W2");
        if (hidden <= 0) hidden = b1.length > 0 ? b1.length : w1.length;

        int d = featureKeys.isEmpty() ? minLen(minObj, maxObj) : featureKeys.size();
        // 输出维度以 W2/b2 为准：混合头模型 labels 只有 12 个控制名，输出是 20 维
        int c;
        if (b2.length > 0) c = b2.length;
        else if (w2.length > 0) c = w2.length;
        else c = Math.max(1, labels.size());
        if (d <= 0) d = w1[0].length;

        // 扁平数组 → 二维
        w1 = reshape(w1, hidden, d, "W1");
        w2 = reshape(w2, c, hidden, "W2");

        if (featureKeys.isEmpty()) {
            featureKeys = placeholder("f", d);
        }
        if (labels.isEmpty()) {
            labels = placeholder("out", c);
        }

        double[] lo = arrayPad(doubles(minObj), d, 0.0);
        double[] hi = arrayPad(doubles(maxObj), d, 1.0);

        // 混合头（raw-input 模型）
        Head head = parseHead(root, c);

        // 维度校验：训练器和推理器对不上时必须立刻报错，否则静默输出垃圾
        check(w1.length == hidden, "W1 行数 " + w1.length + " != hidden " + hidden);
        check(b1.length == hidden, "b1 长度 " + b1.length + " != hidden " + hidden);
        check(w2.length == c, "W2 行数 " + w2.length + " != 输出维度 " + c);
        check(b2.length == c, "b2 长度 " + b2.length + " != 输出维度 " + c);
        for (int k = 0; k < hidden; k++) {
            check(w1[k].length == d, "W1[" + k + "] 长度 " + w1[k].length + " != 输入维度 " + d);
        }
        for (int k = 0; k < c; k++) {
            check(w2[k].length == hidden, "W2[" + k + "] 长度 " + w2[k].length + " != hidden " + hidden);
        }
        check(featureKeys.size() == d, "featureKeys 数量 " + featureKeys.size() + " != 输入维度 " + d);
        if (head == null) {
            check(labels.size() == c, "labels 数量 " + labels.size() + " != 输出维度 " + c);
        } else {
            check(head.binaryOffset() + head.binaryCount() <= c,
                    "head.binary 越界：offset " + head.binaryOffset() + " + " + head.binaryCount()
                            + " > " + c);
            check(head.regressionOffset() + head.regressionCount() <= c,
                    "head.regression 越界：offset " + head.regressionOffset() + " + "
                            + head.regressionCount() + " > " + c);
            check(head.hotbarOffset() + head.hotbarClasses() <= c,
                    "head.hotbar 越界：offset " + head.hotbarOffset() + " + "
                            + head.hotbarClasses() + " > " + c);
        }

        return new MlpPolicy(version, featureKeys, labels, hidden, c, lo, hi, w1, b1, w2, b2,
                Json.asObject(root.get("metrics")), head);
    }

    /** 解析 head 元数据；没有 head 字段返回 null（C# 单 softmax 模型）。 */
    private static Head parseHead(Map<String, Object> root, int outDim) {
        Map<String, Object> h = Json.asObject(root.get("head"));
        if (h.isEmpty()) return null;
        Map<String, Object> off = Json.asObject(h.get("offsets"));

        List<String> binary = Json.toStringList(h.get("binary"));
        if (binary.isEmpty()) {
            binary = List.of("forward", "back", "left", "right", "jump", "sprint",
                    "sneak", "attack", "use");
        }
        int binaryOffset = Json.asInt(off.get("binary"), 0);

        List<String> regNames = new ArrayList<>();
        List<Double> regScales = new ArrayList<>();
        for (Object o : Json.asList(h.get("regression"))) {
            Map<String, Object> r = Json.asObject(o);
            regNames.add(Json.asString(r.get("name"), "out" + regNames.size()));
            regScales.add(Json.asDouble(r.get("scale"), 1.0));
        }
        if (regNames.isEmpty()) {
            regNames.add("yaw_delta");
            regNames.add("pitch_delta");
            regScales.add(10.0);
            regScales.add(10.0);
        }
        int regressionOffset = Json.asInt(off.get("regression"), binaryOffset + binary.size());

        int hotbarClasses = Json.asInt(Json.asObject(h.get("hotbar")).get("classes"), 9);
        int hotbarOffset = Json.asInt(off.get("hotbar"), regressionOffset + regNames.size());
        int declared = Json.asInt(h.get("outDim"), Json.asInt(off.get("outDim"), outDim));
        return new Head(binaryOffset, binary, regressionOffset, regNames, regScales,
                hotbarOffset, hotbarClasses, declared);
    }

    /* -------------------------------- 推理 -------------------------------- */

    /** 按 featureKeys 把原始特征名→值映射成定长向量；缺失特征按 0。 */
    public double[] featureVector(Map<String, ? extends Number> features) {
        double[] out = new double[featureKeys.size()];
        if (features == null) return out;
        for (int k = 0; k < out.length; k++) {
            Number n = features.get(featureKeys.get(k));
            if (n != null) out[k] = n.doubleValue();
        }
        return out;
    }

    /**
     * 前向：raw（未归一化，长度 = 输入维度）→ 输出（长度 = 输出维度）。
     * 归一化用模型里的逐特征 min/max；min==max 的常量特征按 0 处理。
     */
    public double[] forward(double[] raw) {
        if (raw == null) throw new IllegalArgumentException("MLP 输入为 null");
        int d = featureKeys.size();
        if (raw.length != d) {
            throw new IllegalArgumentException("MLP 输入维度 " + raw.length + " != 模型输入维度 " + d);
        }
        int h = hidden;
        double[] hiddenVals = new double[h];
        for (int k = 0; k < h; k++) {
            double s = b1[k];
            double[] row = w1[k];
            for (int j = 0; j < d; j++) {
                s += row[j] * norm(raw[j], j);
            }
            hiddenVals[k] = s > 0 ? s : 0.0;   // ReLU
        }
        int c = outDim;
        double[] out = new double[c];
        for (int k = 0; k < c; k++) {
            double s = b2[k];
            double[] row = w2[k];
            for (int j = 0; j < h; j++) {
                s += row[j] * hiddenVals[j];
            }
            out[k] = s;
        }
        return out;
    }

    private double norm(double v, int idx) {
        double lo = idx < min.length ? min[idx] : 0.0;
        double hi = idx < max.length ? max[idx] : 1.0;
        double span = hi - lo;
        if (Math.abs(span) < 1e-12) return 0.0;
        return (v - lo) / span;
    }

    /** 最大输出的下标（并列取第一个）。 */
    public int argmax(double[] values) {
        if (values == null || values.length == 0) return -1;
        int best = 0;
        for (int k = 1; k < values.length; k++) {
            if (values[k] > values[best]) best = k;
        }
        return best;
    }

    public String labelOf(int index) {
        return index >= 0 && index < labels.size() ? labels.get(index) : null;
    }

    /** 直接拿原始输入判一个类别。 */
    public String classify(double[] raw) {
        return labelOf(argmax(forward(raw)));
    }

    /** softmax 概率（数值稳定版）。 */
    public static double[] softmax(double[] logits) {
        if (logits == null || logits.length == 0) return new double[0];
        double m = logits[0];
        for (double v : logits) {
            if (v > m) m = v;
        }
        double[] out = new double[logits.length];
        double sum = 0;
        for (int k = 0; k < logits.length; k++) {
            out[k] = Math.exp(logits[k] - m);
            sum += out[k];
        }
        if (sum <= 0 || Double.isNaN(sum)) {
            // 极端输入下退化成均匀分布，避免 NaN 往下游传
            java.util.Arrays.fill(out, 1.0 / logits.length);
            return out;
        }
        for (int k = 0; k < out.length; k++) out[k] /= sum;
        return out;
    }

    /** 输出 → {label: value}（调试/日志用）。 */
    public Map<String, Double> outputMap(double[] outputs) {
        Map<String, Double> m = new LinkedHashMap<>();
        for (int k = 0; k < labels.size() && k < outputs.length; k++) {
            m.put(labels.get(k), outputs[k]);
        }
        return m;
    }

    /* -------------------------------- 访问器 -------------------------------- */

    public int version() {
        return version;
    }

    public int inputDim() {
        return featureKeys.size();
    }

    public int outputDim() {
        return outDim;
    }

    public int hidden() {
        return hidden;
    }

    public List<String> featureKeys() {
        return featureKeys;
    }

    public List<String> labels() {
        return labels;
    }

    /** 混合头元数据（C# 单 softmax 模型为 null）。 */
    public Head head() {
        return head;
    }

    public double[] normMin() {
        return min.clone();
    }

    public double[] normMax() {
        return max.clone();
    }

    /** 训练指标（原样保留，可能为空）。 */
    public Map<String, Object> metrics() {
        return metrics;
    }

    /* -------------------------------- 解析工具 -------------------------------- */

    private static void check(boolean cond, String msg) {
        if (!cond) throw new IllegalArgumentException("model.json 维度不一致：" + msg);
    }

    private static int minLen(Object a, Object b) {
        return Math.min(Json.asList(a).size(), Json.asList(b).size());
    }

    private static List<String> placeholder(String prefix, int n) {
        List<String> l = new ArrayList<>(n);
        for (int k = 0; k < n; k++) l.add(prefix + k);
        return l;
    }

    private static List<String> firstStringList(Map<String, Object> root, String... keys) {
        for (String k : keys) {
            if (root.containsKey(k)) return Json.toStringList(root.get(k));
        }
        return List.of();
    }

    private static double[] doubles(Object v) {
        return Json.toDoubleArray(v);
    }

    private static double[] arrayPad(double[] a, int n, double fill) {
        if (a.length == n) return a;
        double[] out = new double[n];
        java.util.Arrays.fill(out, fill);
        System.arraycopy(a, 0, out, 0, Math.min(a.length, n));
        return out;
    }

    /**
     * 读二维矩阵：支持 [[...],[...]] 与扁平 [...]。
     * 扁平数组在这里只做"原样包装"，reshape() 里按已知行列数展开。
     */
    private static double[][] matrix(Object v) {
        List<Object> list = Json.asList(v);
        if (list.isEmpty()) return new double[0][];
        if (list.get(0) instanceof List) {
            double[][] out = new double[list.size()][];
            for (int k = 0; k < list.size(); k++) {
                out[k] = Json.toDoubleArray(list.get(k));
            }
            return out;
        }
        // 扁平数组：先包成一行，reshape 时再按目标行列拆
        return new double[][]{Json.toDoubleArray(list)};
    }

    private static double[][] reshape(double[][] m, int rows, int cols, String name) {
        if (m.length == rows && (rows == 0 || m[0].length == cols)) return m;
        // 扁平数组（matrix() 包成了 1 行）
        if (m.length == 1 && m[0].length == rows * cols) {
            double[][] out = new double[rows][cols];
            for (int r = 0; r < rows; r++) {
                System.arraycopy(m[0], r * cols, out[r], 0, cols);
            }
            return out;
        }
        // 行数对但列数不对 → 交给调用方后面的校验报具体错误
        return m;
    }
}
