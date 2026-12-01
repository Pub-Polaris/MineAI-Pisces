import com.dshmc.brain.Schedule;
import com.dshmc.brain.Schedule.Phase;
import com.dshmc.brain.Schedule.Slot;

/**
 * Schedule（T1 日程层）纯函数单测。
 *
 * 覆盖：13 个边界 tick、5 个时辰槽位、weightMultiplier 三种情况、
 * outdoorSafe 安全/不安全两组；外加一个负 dayTime 的环形归一。
 */
public final class ScheduleTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        // ---- 13 个边界 tick ----
        long[] ticks = {
                0, 999, 1000, 4999, 5000, 8999, 9000,
                11999, 12000, 12999, 13000, 22999, 23000
        };
        Phase[] want = {
                Phase.DAWN, Phase.DAWN,
                Phase.MORNING, Phase.MORNING,
                Phase.DAY, Phase.DAY,
                Phase.EVENING, Phase.EVENING, Phase.EVENING, Phase.EVENING,
                Phase.NIGHT, Phase.NIGHT,
                Phase.DAWN
        };
        for (int i = 0; i < ticks.length; i++) {
            Phase got = Schedule.phaseOf(ticks[i]);
            t("tick " + ticks[i] + " -> " + want[i], got == want[i], String.valueOf(got));
        }

        // ---- 5 个槽位 ----
        slot("DAWN", Phase.DAWN, "return_home");
        slot("MORNING", Phase.MORNING, "gather_wood");
        slot("DAY", Phase.DAY, "mine_iron");
        slot("EVENING", Phase.EVENING, "store_items");
        slot("NIGHT", Phase.NIGHT, "sleep");

        // ---- weightMultiplier 三种情况 ----
        double pref = Schedule.weightMultiplier(Phase.DAWN, "return_home");
        double pref2 = Schedule.weightMultiplier(Phase.DAY, "mine_iron");
        double pref3 = Schedule.weightMultiplier(Phase.NIGHT, "sleep");
        t("偏好目标 ×1.25", eq(pref, 1.25) && eq(pref2, 1.25) && eq(pref3, 1.25),
                pref + "/" + pref2 + "/" + pref3);

        double forb = Schedule.weightMultiplier(Phase.NIGHT, "mine_iron");
        double forb2 = Schedule.weightMultiplier(Phase.NIGHT, "explore");
        t("夜里禁止目标 ×0.5", eq(forb, 0.5) && eq(forb2, 0.5), forb + "/" + forb2);

        double neutral = Schedule.weightMultiplier(Phase.DAY, "gather_wood");
        double neutral2 = Schedule.weightMultiplier(Phase.NIGHT, "gather_wood");
        double neutral3 = Schedule.weightMultiplier(Phase.DAY, null);
        t("其余目标 ×1.0", eq(neutral, 1.0) && eq(neutral2, 1.0) && eq(neutral3, 1.0),
                neutral + "/" + neutral2 + "/" + neutral3);

        // ---- outdoorSafe 真假两组 ----
        boolean safe = Schedule.outdoorSafe(Phase.DAY, false, 20)
                && Schedule.outdoorSafe(Phase.DAY, false, 10)
                && Schedule.outdoorSafe(Phase.MORNING, false, 16);
        t("白天 + 怪不近 -> 户外安全", safe, String.valueOf(safe));

        boolean unsafe = !Schedule.outdoorSafe(Phase.NIGHT, true, 999)
                && !Schedule.outdoorSafe(Phase.DAY, true, 999)
                && !Schedule.outdoorSafe(Phase.DAY, false, 9.99)
                && !Schedule.outdoorSafe(Phase.NIGHT, false, 999);
        t("夜里 / 怪<10 格 -> 户外不安全", unsafe, String.valueOf(unsafe));

        // ---- 额外：负 dayTime 环形归一 ----
        Phase wrap = Schedule.phaseOf(-1000);
        t("-1000 归一成 23000 -> DAWN", wrap == Phase.DAWN, String.valueOf(wrap));

        System.out.println("\nSchedule: " + pass + " passed / " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static void slot(String label, Phase phase, String goal) {
        Slot s = Schedule.slotFor(phase);
        boolean ok = s != null && s.phase() == phase && goal.equals(s.preferredGoal())
                && s.note() != null && !s.note().isEmpty();
        t("slot " + label + " -> " + goal, ok, String.valueOf(s));
    }

    private static boolean eq(double got, double want) {
        return Math.abs(got - want) < 1e-9;
    }

    private static void t(String name, boolean cond, String detail) {
        if (cond) pass++;
        else {
            fail++;
            System.out.println("    FAIL " + name + "  (got " + detail + ")");
        }
    }

    private ScheduleTest() {}
}
