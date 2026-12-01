package com.dshmc.bridge;

import com.dshmc.bridge.AStar;
import com.dshmc.bridge.FallProbe;

import java.util.List;

/** 坠落伤害探针单测（对齐用户给的 8.1 伤害计算矩阵 + 3×3 落点选择）。 */
public final class FallProbeTest {

    private static int pass = 0;
    private static int fail = 0;

    private static final class W implements AStar.Voxels {
        final java.util.Map<String, String> map = new java.util.HashMap<>();

        void set(int x, int y, int z, String id) {
            map.put(x + "," + y + "," + z, id);
        }

        @Override
        public String idAt(int x, int y, int z) {
            return map.getOrDefault(x + "," + y + "," + z, "air");
        }
    }

    public static void main(String[] args) {
        // 8.1 伤害计算测试（用户给的矩阵）
        t("安全高度 3 石头 = 0", FallProbe.fallDamage(3, "stone") == 0);
        t("最小伤害 4 石头 = 1", FallProbe.fallDamage(4, "stone") == 1);
        t("边界 15 石头 = 12", FallProbe.fallDamage(15, "stone") == 12);
        t("危险 16 石头 = 13", FallProbe.fallDamage(16, "stone") == 13);
        t("水 30 = 0", FallProbe.fallDamage(30, "water") == 0);
        t("干草 8 = 1", FallProbe.fallDamage(8, "hay_block") == 1);
        t("蜂蜜 8 = 1", FallProbe.fallDamage(8, "honey_block") == 1);
        t("床 8 = 3", FallProbe.fallDamage(8, "bed") == 3);
        t("黏液块 = 0", FallProbe.fallDamage(20, "slime_block") == 0);
        t("细雪 8 = 4", FallProbe.fallDamage(8, "powder_snow") == 4);

        // 单列探测
        W w = new W();
        w.set(0, -1, 0, "stone");
        FallProbe.Landing l = FallProbe.probeColumn(w, 0, 0, 10);
        t("单列探测找到落点", l != null);
        if (l != null) {
            t("落点 y = 0", l.landingY() == 0);
            t("fallDistance = 10", l.fallDistance() == 10);
            t("damage = 7（10-3）", l.damage() == 7);
        }
        t("没有地面返回 null", FallProbe.probeColumn(w, 5, 5, 10) == null);

        // 3×3 探测：hp=10, target=8 → 预算 2
        W w2 = new W();
        // 中心 6 格落差→伤害3（危险）；旁边 4 格落差→伤害1（安全）
        w2.set(0, -1, 0, "stone");
        w2.set(1, 5, 0, "stone");
        FallProbe.Result r = FallProbe.probe3x3(w2, 0, 0, 10, 10, 8);
        t("3×3 有安全落点", r.hasSafeLanding());
        boolean safeOnly4 = r.safe().stream().allMatch(x -> x.fallDistance() == 4);
        boolean dangerousHas6 = r.dangerous().stream().anyMatch(x -> x.fallDistance() == 10);
        t("安全落点只含 4 格（伤害1 ≤ 预算2）", safeOnly4);
        t("10 格落差被判危险", dangerousHas6);

        // 选择最佳落点：落差最小 → 伤害
        FallProbe.Landing a = new FallProbe.Landing(0, 0, 5, 5, 2, "stone");
        FallProbe.Landing b = new FallProbe.Landing(1, 0, 6, 4, 1, "stone");
        FallProbe.Landing c = new FallProbe.Landing(2, 0, 6, 4, 1, "stone");
        List<FallProbe.Landing> safe = List.of(a, b, c);
        FallProbe.Landing best = FallProbe.chooseBestLanding(safe, 5, 0);
        t("优先落差最小", best.fallDistance() == 4);
        t("同落差优先离目标近", best.x() == 2);

        System.out.println("\n  FallProbe: " + pass + " passed / " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static void t(String name, boolean cond) {
        if (cond) pass++;
        else {
            fail++;
            System.out.println("    FAIL " + name);
        }
    }

    private FallProbeTest() {}
}
