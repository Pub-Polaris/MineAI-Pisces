import com.dshmc.brain.Look;

/** Look（视线/跑）纯函数单测。 */
public final class LookTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        t("wrap 190 -> -170", Math.abs(Look.wrap(190f) + 170f) < 0.01f,
                String.valueOf(Look.wrap(190f)));
        t("wrap -190 -> 170", Math.abs(Look.wrap(-190f) - 170f) < 0.01f,
                String.valueOf(Look.wrap(-190f)));

        // 平滑转向：每 tick 最多 maxStep，且走最短弧
        t("approach 限速", Math.abs(Look.approach(0f, 90f, 6f) - 6f) < 0.01f,
                String.valueOf(Look.approach(0f, 90f, 6f)));
        t("approach 跨 180 走短弧", Math.abs(Look.approach(170f, -170f, 6f) - 176f) < 0.01f,
                String.valueOf(Look.approach(170f, -170f, 6f)));

        // 扫视/俯仰幅度有界
        boolean yawBounded = true;
        boolean pitchBounded = true;
        for (long tick = 0; tick < 400; tick += 10) {
            float y = Look.walkYawOffset(tick, 1.3f, 6f);
            if (y < -9 || y > 9) yawBounded = false;
            float p = Look.walkPitch(tick, 1.3f);
            if (p < 0 || p > 16) pitchBounded = false;
        }
        t("扫视幅度有界 ±9 度", yawBounded, "out of range");
        t("俯仰范围 0~16 度", pitchBounded, "out of range");

        // 跑的门槛
        t("路长且状态好 -> 跑", Look.shouldSprint(20, false, 20, 20, true), "no");
        t("要跳就不跑", !Look.shouldSprint(20, true, 20, 20, true), "sprint");
        t("路短不跑", !Look.shouldSprint(4, false, 20, 20, true), "sprint");
        t("低血不跑", !Look.shouldSprint(20, false, 8, 20, true), "sprint");
        t("太饿不跑", !Look.shouldSprint(20, false, 20, 5, true), "sprint");
        t("配置关闭不跑", !Look.shouldSprint(20, false, 20, 20, false), "sprint");

        System.out.println("\n  Look: " + pass + " passed / " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static void t(String name, boolean cond, String detail) {
        if (cond) pass++;
        else {
            fail++;
            System.out.println("    FAIL " + name + "  (got " + detail + ")");
        }
    }

    private LookTest() {}
}
