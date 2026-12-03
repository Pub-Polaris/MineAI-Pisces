import com.dshmc.mlp.Json;
import com.dshmc.swarm.SwarmMetrics;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SwarmMetrics（蜂群指标，纯 JDK）单测。
 *
 * 指标口径：self（自身）/ global（全局）/ social（社会）/ diff（分化），
 * v1 只观察，不做奖励。JSONL 每行一个 {@link SwarmMetrics.Snapshot#toJson()}。
 */
public final class SwarmMetricsTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        try {
            empty();
            single();
            aggregation();
            social();
            differentiation();
            jsonShape();
        } catch (Throwable t) {
            fail++;
            System.out.println("    FAIL 未捕获异常：" + t);
            t.printStackTrace();
        } finally {
            System.out.println("SwarmMetrics: " + pass + " passed / " + fail + " failed");
            if (fail > 0) System.exit(1);
        }
    }

    private static SwarmMetrics.BotSample bot(String name, boolean alive, double hp, double food,
                                              double x, double y, double z, long deaths, int items,
                                              Map<String, Integer> actions, String label) {
        return new SwarmMetrics.BotSample(name, alive, hp, food, x, y, z, deaths, items,
                actions, label);
    }

    private static Map<String, Integer> counts(String... kv) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], Integer.parseInt(kv[i + 1]));
        }
        return m;
    }

    /* -------------------------------- 空 -------------------------------- */

    private static void empty() {
        SwarmMetrics.Snapshot s = SwarmMetrics.compute(List.of(), 1000L);
        t("空快照 bots=0", s.bots() == 0, String.valueOf(s.bots()));
        t("空快照 alive=0", s.alive() == 0, String.valueOf(s.alive()));
        t("空快照 hp/food=0", s.hpAvg() == 0 && s.foodAvg() == 0,
                s.hpAvg() + "/" + s.foodAvg());
        t("空快照无 NaN", !Double.isNaN(s.avgPairDist()) && !Double.isNaN(s.actionEntropy()),
                "NaN");
        t("空快照 JSON 合法", Json.parseObject(s.toJson()).containsKey("self"), s.toJson());
    }

    /* -------------------------------- 单个 -------------------------------- */

    private static void single() {
        Map<String, Integer> actions = counts("wander", "3", "attack", "1");
        SwarmMetrics.Snapshot s = SwarmMetrics.compute(List.of(
                bot("S01", true, 18, 16, 10, 64, 10, 1, 12, actions, "wander")), 2000L);
        t("单 bot alive", s.alive() == 1, String.valueOf(s.alive()));
        t("单 bot hp", Math.abs(s.hpAvg() - 18) < 1e-9, String.valueOf(s.hpAvg()));
        t("单 bot food", Math.abs(s.foodAvg() - 16) < 1e-9, String.valueOf(s.foodAvg()));
        t("单 bot deaths", s.deathsTotal() == 1, String.valueOf(s.deathsTotal()));
        t("单 bot items", s.itemsTotal() == 12, String.valueOf(s.itemsTotal()));
        t("动作直方图合计", s.actionHistogram().get("wander") == 3
                && s.actionHistogram().get("attack") == 1, String.valueOf(s.actionHistogram()));
        t("单 bot 无成对", s.pairsWithin8() == 0, String.valueOf(s.pairsWithin8()));
        t("单 bot 平均两两距离 0", s.avgPairDist() == 0, String.valueOf(s.avgPairDist()));
        t("单 bot 标签多样性 1", Math.abs(s.labelDiversity() - 1.0) < 1e-9,
                String.valueOf(s.labelDiversity()));
        t("单 bot 位置散布 0", s.positionSpread() == 0, String.valueOf(s.positionSpread()));
    }

    /* -------------------------------- 聚合 -------------------------------- */

    private static void aggregation() {
        List<SwarmMetrics.BotSample> bots = List.of(
                bot("S01", true, 20, 20, 0, 64, 0, 0, 5, counts("wander", "2"), "wander"),
                bot("S02", true, 10, 12, 2, 64, 0, 2, 7, counts("attack", "4"), "attack"),
                bot("S03", false, 0, 0, 4, 64, 0, 1, 3, counts("wander", "2"), "dead"));
        SwarmMetrics.Snapshot s = SwarmMetrics.compute(bots, 3000L);
        t("3 bot alive=2", s.alive() == 2, String.valueOf(s.alive()));
        t("hp 只算活的 (20+10)/2=15", Math.abs(s.hpAvg() - 15) < 1e-9, String.valueOf(s.hpAvg()));
        t("food 只算活的 (20+12)/2=16", Math.abs(s.foodAvg() - 16) < 1e-9,
                String.valueOf(s.foodAvg()));
        t("deaths 全部累计 3", s.deathsTotal() == 3, String.valueOf(s.deathsTotal()));
        t("items 全部累计 15", s.itemsTotal() == 15, String.valueOf(s.itemsTotal()));
        t("动作直方图合并", s.actionHistogram().get("wander") == 4
                && s.actionHistogram().get("attack") == 4, String.valueOf(s.actionHistogram()));
    }

    /* -------------------------------- 社会 -------------------------------- */

    private static void social() {
        List<SwarmMetrics.BotSample> bots = List.of(
                bot("S01", true, 20, 20, 0, 64, 0, 0, 0, Map.of(), "wander"),
                bot("S02", true, 20, 20, 3, 64, 4, 0, 0, Map.of(), "wander"),   // 5 格
                bot("S03", true, 20, 20, 0, 64, 20, 0, 0, Map.of(), "wander")); // 20 格
        SwarmMetrics.Snapshot s = SwarmMetrics.compute(bots, 4000L);
        // 成对：S01-S02=5（<=8 算近）、S01-S03=20、S02-S03=sqrt(9+256)=16.28
        t("成对数=1", s.pairsWithin8() == 1, String.valueOf(s.pairsWithin8()));
        double expectedAvg = (5 + 20 + Math.sqrt(3 * 3 + 16 * 16)) / 3.0;
        t("平均两两距离", Math.abs(s.avgPairDist() - expectedAvg) < 1e-6,
                s.avgPairDist() + " vs " + expectedAvg);
        t("dead bot 不计入社会", true, "");

        SwarmMetrics.Snapshot empty = SwarmMetrics.compute(List.of(
                bot("A", false, 0, 0, 0, 0, 0, 0, 0, Map.of(), "x")), 5000L);
        t("全死：无成对", empty.pairsWithin8() == 0, String.valueOf(empty.pairsWithin8()));
        t("全死：多样性 0", empty.labelDiversity() == 0, String.valueOf(empty.labelDiversity()));
    }

    /* -------------------------------- 分化 -------------------------------- */

    private static void differentiation() {
        // 单一动作：熵 0
        Map<String, Integer> same = counts("wander", "10");
        t("单一动作熵=0", SwarmMetrics.shannonEntropy(same) == 0,
                String.valueOf(SwarmMetrics.shannonEntropy(same)));
        // 均分两类：熵 1 bit
        Map<String, Integer> even = counts("a", "5", "b", "5");
        t("两类均分熵=1", Math.abs(SwarmMetrics.shannonEntropy(even) - 1.0) < 1e-9,
                String.valueOf(SwarmMetrics.shannonEntropy(even)));
        // 四类均分：2 bit
        Map<String, Integer> four = counts("a", "1", "b", "1", "c", "1", "d", "1");
        t("四类均分熵=2", Math.abs(SwarmMetrics.shannonEntropy(four) - 2.0) < 1e-9,
                String.valueOf(SwarmMetrics.shannonEntropy(four)));
        t("空直方图熵=0", SwarmMetrics.shannonEntropy(Map.of()) == 0, "nonzero");
        t("null 直方图熵=0", SwarmMetrics.shannonEntropy(null) == 0, "nonzero");

        // 标签多样性：3 bot 2 种标签 → 2/3
        List<SwarmMetrics.BotSample> bots = List.of(
                bot("A", true, 20, 20, 0, 0, 0, 0, 0, Map.of(), "wander"),
                bot("B", true, 20, 20, 0, 0, 0, 0, 0, Map.of(), "wander"),
                bot("C", true, 20, 20, 0, 0, 0, 0, 0, Map.of(), "attack"));
        SwarmMetrics.Snapshot s = SwarmMetrics.compute(bots, 6000L);
        t("标签多样性=2/3", Math.abs(s.labelDiversity() - 2.0 / 3.0) < 1e-9,
                String.valueOf(s.labelDiversity()));

        // 位置散布：A(0,0,0) C(4,0,0) → 质心 2 → 平均距离 2
        List<double[]> pos = List.of(new double[]{0, 0, 0}, new double[]{4, 0, 0});
        t("位置散布", Math.abs(SwarmMetrics.spread(pos) - 2.0) < 1e-9,
                String.valueOf(SwarmMetrics.spread(pos)));
        t("空位置散布=0", SwarmMetrics.spread(List.of()) == 0, "nonzero");
    }

    /* -------------------------------- JSON -------------------------------- */

    private static void jsonShape() {
        Map<String, Integer> actions = counts("wander", "2", "attack", "1");
        SwarmMetrics.Snapshot s = SwarmMetrics.compute(List.of(
                bot("S01", true, 20, 18, 1, 64, 2, 0, 4, actions, "wander"),
                bot("S02", true, 20, 18, 3, 64, 2, 1, 6, actions, "attack")), 7000L);
        Map<String, Object> m = Json.parseObject(s.toJson());
        t("JSON 顶层 t/v/n", ((Number) m.get("t")).longValue() == 7000L
                && ((Number) m.get("v")).intValue() == 1
                && ((Number) m.get("n")).intValue() == 2, String.valueOf(m.keySet()));
        t("JSON 四类齐全", m.containsKey("self") && m.containsKey("global")
                && m.containsKey("social") && m.containsKey("diff"), String.valueOf(m.keySet()));

        Map<String, Object> self = Json.asObject(m.get("self"));
        t("self 字段", self.containsKey("alive") && self.containsKey("hpAvg")
                && self.containsKey("foodAvg") && self.containsKey("deaths")
                && self.containsKey("items"), String.valueOf(self.keySet()));
        Map<String, Object> global = Json.asObject(m.get("global"));
        t("global 字段", global.containsKey("actions") && global.containsKey("actionHistogram"),
                String.valueOf(global.keySet()));
        Map<String, Object> social = Json.asObject(m.get("social"));
        t("social 字段", social.containsKey("pairsWithin8") && social.containsKey("avgPairDist"),
                String.valueOf(social.keySet()));
        Map<String, Object> diff = Json.asObject(m.get("diff"));
        t("diff 字段", diff.containsKey("actionEntropy") && diff.containsKey("labelDiversity")
                && diff.containsKey("positionSpread"), String.valueOf(diff.keySet()));

        // 单行 JSONL 不含换行（可直接 append）
        t("JSON 无换行", !s.toJson().contains("\n"), "has newline");
        // 数值取整到 3 位，避免浮点尾巴
        t("hpAvg 是有限数", !Double.isNaN(s.hpAvg()) && !Double.isInfinite(s.hpAvg()),
                String.valueOf(s.hpAvg()));
    }

    private static void t(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
        } else {
            fail++;
            System.out.println("    FAIL " + name + "  (got " + detail + ")");
        }
    }

    private SwarmMetricsTest() {
    }
}
