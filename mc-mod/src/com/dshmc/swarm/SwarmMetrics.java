package com.dshmc.swarm;

import com.dshmc.mlp.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 蜂群指标（纯 JDK，可单测）—— v1 **只观察**，不参与训练/奖励。
 *
 * 每 5 秒落一行 JSONL，四类指标对应 docs/DSH/MLP与100bot_261203.md 的口径：
 * <pre>
 * self  自身正反馈：存活率、hp/food、资源积累、死亡
 * global 全局正反馈：动作总量与分布（世界操作的可观测代理）
 * social 社会正反馈：8 格内成对数量、平均两两距离
 * diff   分化：动作分布熵、当前行为标签多样性、群体位置散布
 * </pre>
 *
 * 这些只是"可观测证据"，不是对内在状态的断言（本体论开放）。
 */
public final class SwarmMetrics {

    /** 单个 bot 的一次采样（由 SwarmRuntime 从真身读出来）。 */
    public record BotSample(String name, boolean alive, double hp, double food,
                            double x, double y, double z, long deaths, int itemsTotal,
                            Map<String, Integer> actionCounts, String currentLabel) {

        public BotSample {
            if (actionCounts == null) actionCounts = Map.of();
            if (currentLabel == null) currentLabel = "?";
        }
    }

    /** 一次群体快照（可直接 toLine 落盘）。 */
    public record Snapshot(long t, int version, int bots, int alive,
                           double hpAvg, double foodAvg, long deathsTotal, int itemsTotal,
                           Map<String, Integer> actionHistogram,
                           int pairsWithin8, double avgPairDist,
                           double positionSpread, double actionEntropy, double labelDiversity,
                           Map<String, Integer> globalResources) {

        public Snapshot(long t, int version, int bots, int alive,
                        double hpAvg, double foodAvg, long deathsTotal, int itemsTotal,
                        Map<String, Integer> actionHistogram,
                        int pairsWithin8, double avgPairDist,
                        double positionSpread, double actionEntropy, double labelDiversity) {
            this(t, version, bots, alive, hpAvg, foodAvg, deathsTotal, itemsTotal,
                    actionHistogram, pairsWithin8, avgPairDist, positionSpread, actionEntropy,
                    labelDiversity, Map.of());
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("t", t);
            m.put("v", version);
            m.put("n", bots);

            Map<String, Object> self = new LinkedHashMap<>();
            self.put("alive", alive);
            self.put("hpAvg", round(hpAvg));
            self.put("foodAvg", round(foodAvg));
            self.put("deaths", deathsTotal);
            self.put("items", itemsTotal);
            m.put("self", self);

            Map<String, Object> global = new LinkedHashMap<>();
            int total = 0;
            for (int v : actionHistogram.values()) total += v;
            global.put("actions", total);
            global.put("actionHistogram", actionHistogram);
            int resourceTotal = 0;
            for (int v : globalResources.values()) resourceTotal += v;
            global.put("resources", globalResources);
            global.put("resourceTotal", resourceTotal);
            m.put("global", global);

            Map<String, Object> social = new LinkedHashMap<>();
            social.put("pairsWithin8", pairsWithin8);
            social.put("avgPairDist", round(avgPairDist));
            m.put("social", social);

            Map<String, Object> diff = new LinkedHashMap<>();
            diff.put("actionEntropy", round(actionEntropy));
            diff.put("labelDiversity", round(labelDiversity));
            diff.put("positionSpread", round(positionSpread));
            m.put("diff", diff);
            return m;
        }

        public String toJson() {
            return Json.stringify(toMap());
        }
    }

    private static final double SOCIAL_RADIUS = 8.0;

    private SwarmMetrics() {
    }

    /** 汇总一次快照。空列表也返回合法快照（全 0）。 */
    public static Snapshot compute(List<BotSample> bots, long now) {
        return compute(bots, now, Map.of());
    }

    public static Snapshot compute(List<BotSample> bots, long now, Map<String, Integer> globalResources) {
        int n = bots == null ? 0 : bots.size();
        Map<String, Integer> hist = new LinkedHashMap<>();
        long deaths = 0;
        int items = 0;
        int alive = 0;
        double hpSum = 0;
        double foodSum = 0;
        List<double[]> alivePos = new ArrayList<>();
        List<String> labels = new ArrayList<>();

        if (bots != null) {
            for (BotSample b : bots) {
                deaths += b.deaths();
                items += b.itemsTotal();
                for (Map.Entry<String, Integer> e : b.actionCounts().entrySet()) {
                    hist.merge(e.getKey(), e.getValue(), Integer::sum);
                }
                if (b.alive()) {
                    alive++;
                    hpSum += b.hp();
                    foodSum += b.food();
                    alivePos.add(new double[]{b.x(), b.y(), b.z()});
                    labels.add(b.currentLabel());
                }
            }
        }

        double hpAvg = alive == 0 ? 0 : hpSum / alive;
        double foodAvg = alive == 0 ? 0 : foodSum / alive;

        // ---- 社会：8 格内成对 + 平均两两距离（只看活着的） ----
        int pairsClose = 0;
        double pairDistSum = 0;
        int pairCount = 0;
        for (int i = 0; i < alivePos.size(); i++) {
            for (int j = i + 1; j < alivePos.size(); j++) {
                double d = dist(alivePos.get(i), alivePos.get(j));
                pairCount++;
                pairDistSum += d;
                if (d <= SOCIAL_RADIUS) pairsClose++;
            }
        }
        double avgPairDist = pairCount == 0 ? 0 : pairDistSum / pairCount;

        // ---- 分化：动作熵 / 标签多样性 / 位置散布 ----
        double entropy = shannonEntropy(hist);
        double labelDiversity = alive == 0 ? 0 : distinct(labels) / (double) alive;
        double spread = spread(alivePos);

        return new Snapshot(now, 1, n, alive, hpAvg, foodAvg, deaths, items, hist,
                pairsClose, avgPairDist, spread, entropy, labelDiversity, globalResources);
    }

    /** 香农熵（bit）。空/单一类别为 0。 */
    public static double shannonEntropy(Map<String, Integer> counts) {
        if (counts == null) return 0;
        long total = 0;
        for (int v : counts.values()) {
            if (v > 0) total += v;
        }
        if (total <= 0) return 0;
        double h = 0;
        for (int v : counts.values()) {
            if (v <= 0) continue;
            double p = v / (double) total;
            h -= p * (Math.log(p) / Math.log(2));
        }
        return Math.max(0, h);
    }

    /** 位置散布：到质心的平均距离（格）。 */
    public static double spread(List<double[]> positions) {
        if (positions == null || positions.isEmpty()) return 0;
        double cx = 0, cy = 0, cz = 0;
        for (double[] p : positions) {
            cx += p[0];
            cy += p[1];
            cz += p[2];
        }
        int n = positions.size();
        cx /= n;
        cy /= n;
        cz /= n;
        double sum = 0;
        for (double[] p : positions) {
            double dx = p[0] - cx, dy = p[1] - cy, dz = p[2] - cz;
            sum += Math.sqrt(dx * dx + dy * dy + dz * dz);
        }
        return sum / n;
    }

    private static int distinct(List<String> values) {
        return new java.util.HashSet<>(values).size();
    }

    private static double dist(double[] a, double[] b) {
        double dx = a[0] - b[0], dy = a[1] - b[1], dz = a[2] - b[2];
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static double round(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0;
        return Math.round(v * 1000.0) / 1000.0;
    }
}
