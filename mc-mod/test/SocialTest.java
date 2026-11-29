import com.dshmc.brain.Social;

/** Social（陪伴第一课）纯函数单测。 */
public final class SocialTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        t("太远 -> 没注意到", Social.decide(20, false, 10, true) == Social.Reaction.NONE,
                String.valueOf(Social.decide(20, false, 10, true)));

        t("人贴脸 -> 看一眼", Social.decide(2, true, 10, false) == Social.Reaction.LOOK,
                String.valueOf(Social.decide(2, true, 10, false)));

        t("有正事 + 人在 8 格 -> 不理（自主）",
                Social.decide(8, true, 10, false) == Social.Reaction.NONE,
                String.valueOf(Social.decide(8, true, 10, false)));

        t("闲着 + 人在 8 格 + 很久没见 -> 走过去",
                Social.decide(8, false, 3600, true) == Social.Reaction.APPROACH,
                String.valueOf(Social.decide(8, false, 3600, true)));

        t("第一次见 + 闲着 -> 走过去",
                Social.decide(8, false, -1, true) == Social.Reaction.APPROACH,
                String.valueOf(Social.decide(8, false, -1, true)));

        t("刚见过 + 闲着 -> 只看一眼",
                Social.decide(8, false, 30, true) == Social.Reaction.LOOK,
                String.valueOf(Social.decide(8, false, 30, true)));

        t("刚见过 + 在忙 -> 不理",
                Social.decide(8, false, 30, false) == Social.Reaction.NONE,
                String.valueOf(Social.decide(8, false, 30, false)));

        System.out.println("\n  Social: " + pass + " passed / " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static void t(String name, boolean cond, String detail) {
        if (cond) pass++;
        else {
            fail++;
            System.out.println("    FAIL " + name + "  (got " + detail + ")");
        }
    }

    private SocialTest() {}
}
