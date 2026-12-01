package com.dshmc.server;

import com.dshmc.bridge.Log;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.neoforged.fml.loading.FMLPaths;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 离线策略推理（M4）：加载 trace-train --policy-out 导出的 policy.json，
 * 只对指定 goal（默认 survive）给出动作建议。
 *
 * 安全原则：只做**建议**——BrainRunner 只接受白名单动作（ATTACK/FLEE/EAT/IDLE），
 * 其余或任何异常都回退规则决策。
 */
public final class PolicyRuntime {

    private PolicyRuntime() {}

    private static final PolicyRuntime INSTANCE = new PolicyRuntime();

    public static PolicyRuntime get() {
        return INSTANCE;
    }

    /** 策略只接管这些目标（目前只有 survive 通过门禁） */
    public static final String GOAL = "survive";

    private volatile boolean loaded = false;
    private volatile boolean enabled = false;
    private volatile String lastError = null;
    private volatile String source = null;
    private List<String> featureKeys = List.of();
    private List<String> classes = List.of();
    private double[] mins = new double[0];
    private double[] maxs = new double[0];
    private double[] weights = new double[0];
    private int dims = 0;

    public boolean isEnabled() {
        return enabled && loaded;
    }

    public String status() {
        if (!loaded) return "未加载" + (lastError == null ? "" : "（上次：" + lastError + "）");
        return (enabled ? "启用" : "停用") + " classes=" + classes.size()
                + " features=" + featureKeys.size() + " 来源=" + source;
    }

    public static Path defaultPath() {
        return FMLPaths.GAMEDIR.get().resolve("dshmc").resolve("policy.json");
    }

    public void setEnabled(boolean on) {
        enabled = on && loaded;
    }

    /** 启动时调用：有文件就加载并启用；没有就跳过。 */
    public void loadIfPresent() {
        load(defaultPath());
    }

    public boolean load(Path file) {
        loaded = false;
        enabled = false;
        try {
            if (file == null || !Files.isRegularFile(file)) {
                lastError = "文件不存在";
                return false;
            }
            String text = Files.readString(file, StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(text).getAsJsonObject();
            List<String> fk = new ArrayList<>();
            for (JsonElement e : o.getAsJsonArray("featureKeys")) fk.add(e.getAsString());
            List<String> cls = new ArrayList<>();
            for (JsonElement e : o.getAsJsonArray("classes")) cls.add(e.getAsString());
            double[] mn = arr(o.getAsJsonArray("mins"));
            double[] mx = arr(o.getAsJsonArray("maxs"));
            double[] w = arr(o.getAsJsonArray("weights"));
            int d = o.get("dims").getAsInt();
            if (fk.size() != mn.length || fk.size() != mx.length) throw new IllegalStateException("特征/归一化长度不一致");
            if (w.length != cls.size() * d) throw new IllegalStateException("权重维度不一致");
            if (d != fk.size() + 1) throw new IllegalStateException("dims != features+1");
            this.featureKeys = List.copyOf(fk);
            this.classes = List.copyOf(cls);
            this.mins = mn;
            this.maxs = mx;
            this.weights = w;
            this.dims = d;
            this.source = file.getFileName().toString();
            this.lastError = null;
            this.loaded = true;
            this.enabled = true;
            Log.info("[POLICY] 已加载 " + file + " classes=" + cls.size()
                    + " features=" + fk.size());
            return true;
        } catch (Throwable t) {
            lastError = String.valueOf(t);
            Log.warn("[POLICY] 加载失败：" + t);
            return false;
        }
    }

    private static double[] arr(JsonArray a) {
        double[] out = new double[a.size()];
        for (int i = 0; i < a.size(); i++) out[i] = a.get(i).getAsDouble();
        return out;
    }

    /** 用 Feature.toMap() 的数值特征做 softmax 推理；返回动作类名（可能 null）。 */
    public String predict(Map<String, Object> featureMap) {
        if (!isEnabled() || featureMap == null) return null;
        try {
            int n = featureKeys.size();
            double[] x = new double[n + 1];
            x[0] = 1;
            for (int i = 0; i < n; i++) {
                Object raw = featureMap.get(featureKeys.get(i));
                double v = raw instanceof Number num ? num.doubleValue() : 0;
                double span = maxs[i] - mins[i];
                double z = span > 0 ? (v - mins[i]) / span : 0;
                x[i + 1] = z < 0 ? 0 : z > 1 ? 1 : z;
            }
            int best = 0;
            double bestScore = -Double.MAX_VALUE;
            for (int c = 0; c < classes.size(); c++) {
                int base = c * dims;
                double s = 0;
                for (int d = 0; d < dims; d++) s += weights[base + d] * x[d];
                if (s > bestScore) {
                    bestScore = s;
                    best = c;
                }
            }
            return classes.get(best);
        } catch (Throwable t) {
            lastError = String.valueOf(t);
            return null;
        }
    }
}
