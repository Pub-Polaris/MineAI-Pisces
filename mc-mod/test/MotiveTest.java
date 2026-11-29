import com.dshmc.brain.Decide;
import com.dshmc.brain.Feature;
import com.dshmc.brain.Motive;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 动机层单测（纯函数，不碰文件/世界）。
 *
 * 重点：
 *   · 动机**不进效用求和**：anchor/code/obsession 是改写/否决，不是加权重
 *   · 优先级：anchor 受威胁 > 回家 > 法典要求 > 执念
 *   · 法典能否决目标层选择，也能否决动机层自己
 */
public final class MotiveTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        // 1) 没有动机 -> 不干预
        t("无动机 -> null", Motive.evaluate(Motive.Input.empty()) == null, "non-null");

        // 2) 夜里离家 20 格 -> 回家（并且必须带上 anchor 的坐标）
        var home = new Motive.Anchor("home1", "home", 100, 64, 100, null, null, 0, 0, 0);
        var nightFar = input(20, 20, 20, false, true, List.of(home), List.of(), List.of());
        var ov = Motive.evaluate(nightFar);
        t("夜里离家远 -> return_home", ov != null && "return_home".equals(ov.goal())
                && "anchor_home".equals(ov.rule()), String.valueOf(ov));
        t("回家带上 anchor 坐标", ov != null && ov.x() != null && ov.x() == 100.0
                && ov.z() != null && ov.z() == 100.0,
                ov == null ? "null" : ov.x() + "," + ov.z());

        // 2b) Decide 的动作必须真的指向 anchor（不是世界出生点）
        var aim = Decide.decide(Feature.defaults(), com.dshmc.brain.Goals.DEFAULT_WEIGHTS,
                null, 0.15, Set.of(), nightFar);
        t("动机回家动作指向 anchor", aim.action() != null
                && aim.action().x() != null && aim.action().x() == 100.0
                && aim.action().z() != null && aim.action().z() == 100.0, String.valueOf(aim.action()));

        // 3) 同样夜里，但只离家 10 格 -> 不干预
        t("夜里离家近 -> 不干预", Motive.evaluate(input(20, 20, 10, false, true,
                List.of(home), List.of(), List.of())) == null, "override");

        // 4) 血低且离家 10 格 -> 回家
        t("血低离家 10 格 -> return_home", "return_home".equals(
                String.valueOf(Motive.evaluate(input(6, 20, 10, false, false,
                        List.of(home), List.of(), List.of())).goal())), "no");

        // 5) 凭依对象受威胁 + 血够 -> 去处理（survive）
        var defend = Motive.evaluate(input(20, 20, 5, true, false,
                List.of(home), List.of(), List.of()));
        t("anchor 受威胁 -> survive", defend != null && "survive".equals(defend.goal())
                && "anchor_defend".equals(defend.rule()), String.valueOf(defend));

        // 6) 受威胁但快死了 -> 不硬拼（交给反射 FLEE），动机层不干预
        var weak = Motive.evaluate(input(5, 20, 5, true, false,
                List.of(home), List.of(), List.of()));
        t("血低受威胁 -> 交给反射", weak == null, String.valueOf(weak));

        // 7) 执念：没做完就一直做
        var obs = Motive.obsession("o1", "囤圆石", "gather_stone", "inventory:cobblestone", 64, 1);
        var pin = Motive.evaluate(input(20, 20, 999, false, false,
                List.of(), List.of(), List.of(obs)));
        t("执念 -> pin gather_stone", pin != null && "gather_stone".equals(pin.goal())
                && "obsession".equals(pin.rule()), String.valueOf(pin));

        // 8) 执念做完了 -> 不再 pin
        var doneObs = new Motive.Obsession("o1", "囤圆石", "gather_stone", "inventory:cobblestone",
                64, 64, 1, 2, true);
        t("执念完成 -> 不 pin", Motive.evaluate(input(20, 20, 999, false, false,
                List.of(), List.of(), List.of(doneObs))) == null, "override");

        // 9) 进度：inventory / distance 两种 metric
        var invInput = input(20, 20, 999, false, false, List.of(), List.of(),
                List.of(new Motive.Obsession("o", "t", "gather_stone", "inventory:oak_log", 10, 0, 0, 0, false)));
        t("进度 inventory", Motive.progress(obs, invInput).value() == 0,
                String.valueOf(Motive.progress(obs, invInput).value()));
        var distObs = new Motive.Obsession("o", "t", "return_home", "distance:0,0", 10, 0, 0, 0, false);
        t("进度 distance", Motive.progress(distObs,
                input(20, 20, 0, false, false, List.of(), List.of(), List.of(), 3, 4)).value() == 5,
                String.valueOf(Motive.progress(distObs, input(20, 20, 0, false, false,
                        List.of(), List.of(), List.of(), 3, 4)).value()));

        // 10) 优先级：受威胁 > 执念
        var both = Motive.evaluate(input(20, 20, 5, true, false,
                List.of(home), List.of(), List.of(obs)));
        t("受威胁优先于执念", both != null && "survive".equals(both.goal()), String.valueOf(both));

        // 11) 法典 forbid：命中否决，未命中放行
        var forbid = new Motive.Code("c1", "forbid", "gather_wood", "always", "不砍樱花树", 0, 0, 0);
        var codeInput = input(20, 20, 999, false, false, List.of(), List.of(forbid), List.of());
        t("forbid 命中", "gather_wood".equals(Motive.vetoGoal(codeInput, "gather_wood")),
                String.valueOf(Motive.vetoGoal(codeInput, "gather_wood")));
        t("forbid 未命中", Motive.vetoGoal(codeInput, "gather_stone") == null, "vetoed");

        // 12) 法典 require（夜里必须回家）
        var require = new Motive.Code("c2", "require", "return_home", "night", "夜里必须回家", 0, 0, 0);
        var reqInput = input(20, 20, 999, false, true, List.of(), List.of(require), List.of());
        var reqOv = Motive.evaluate(reqInput);
        t("require 夜间 -> return_home", reqOv != null && "return_home".equals(reqOv.goal())
                && "code_require".equals(reqOv.rule()), String.valueOf(reqOv));

        // 13) Decide 接线：无动机 -> basis=rule；有执念 -> basis=motive
        Feature f = Feature.defaults();
        var plain = Decide.decide(f);
        t("无动机 basis=rule", "rule".equals(plain.basis()) && plain.ref() == null,
                plain.basis() + "/" + plain.ref());

        var withObs = Decide.decide(f, com.dshmc.brain.Goals.DEFAULT_WEIGHTS, null, 0.15,
                Set.of(), input(20, 20, 999, false, false, List.of(), List.of(), List.of(obs)));
        t("执念驱动 basis=motive", "motive".equals(withObs.basis())
                && "obsession:o1".equals(withObs.ref()), withObs.basis() + "/" + withObs.ref());

        // 14) Decide + 法典：目标层选中的 goal 被禁 -> 换一个（或 idle），并留下 code_veto
        var chosen = plain.goal();
        var forbidChosen = new Motive.Code("c3", "forbid", chosen, "always", "测试", 0, 0, 0);
        var vetoInput = input(20, 20, 999, false, false, List.of(), List.of(forbidChosen), List.of());
        var afterVeto = Decide.decide(f, com.dshmc.brain.Goals.DEFAULT_WEIGHTS, null, 0.15,
                Set.of(), vetoInput);
        t("目标层被法典否决后换目标",
                !chosen.equals(afterVeto.goal()) || "idle".equals(afterVeto.kind()),
                chosen + " -> " + afterVeto.goal());
        t("否决留下 code_veto 痕迹", afterVeto.reason() != null
                && afterVeto.reason().startsWith("code_veto:"), String.valueOf(afterVeto.reason()));

        System.out.println("\n  Motive: " + pass + " passed / " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static Motive.Input input(double hp, double food, double anchorDist,
                                      boolean threatened, boolean night,
                                      List<Motive.Anchor> anchors, List<Motive.Code> codes,
                                      List<Motive.Obsession> obs) {
        return input(hp, food, anchorDist, threatened, night, anchors, codes, obs, 0, 0);
    }

    private static Motive.Input input(double hp, double food, double anchorDist,
                                      boolean threatened, boolean night,
                                      List<Motive.Anchor> anchors, List<Motive.Code> codes,
                                      List<Motive.Obsession> obs, double x, double z) {
        return new Motive.Input(hp, food, anchorDist, threatened, night, anchors, codes, obs,
                Map.of("cobblestone", 0, "oak_log", 0), x, z);
    }

    private static void t(String name, boolean cond, String detail) {
        if (cond) pass++;
        else {
            fail++;
            System.out.println("    FAIL " + name + "  (got " + detail + ")");
        }
    }

    private MotiveTest() {}
}
