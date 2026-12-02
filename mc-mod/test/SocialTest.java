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

        // 陪伴第二课：一起
        t("他动+闲着+离得远 -> 跟一段",
                Social.decideTogether(8, false, true, true, 0, false) == Social.Reaction.FOLLOW,
                String.valueOf(Social.decideTogether(8, false, true, true, 0, false)));
        t("他停了 10 秒+离得近 -> 坐下陪",
                Social.decideTogether(5, false, true, false, 10, false) == Social.Reaction.SIT,
                String.valueOf(Social.decideTogether(5, false, true, false, 10, false)));
        t("有想给他看的东西 -> 拿给他看",
                Social.decideTogether(6, false, true, false, 0, true) == Social.Reaction.SHOW,
                String.valueOf(Social.decideTogether(6, false, true, false, 0, true)));
        t("有正事就不跟",
                Social.decideTogether(8, true, true, true, 0, false) == Social.Reaction.NONE,
                String.valueOf(Social.decideTogether(8, true, true, true, 0, false)));
        t("太远不跟",
                Social.decideTogether(20, false, true, true, 0, false) == Social.Reaction.NONE,
                String.valueOf(Social.decideTogether(20, false, true, true, 0, false)));

        // 自主性门（2026-12-02）：不再“玩家在 24 格内就无条件跟”
        t("闲着+他在动+8 格 -> 跟", Social.shouldFollow(true, true, 8), "true");
        t("闲着+他站着+8 格 -> 不跟（自己过日子）", !Social.shouldFollow(true, false, 8), "false");
        t("在忙+他在动+8 格 -> 不跟", !Social.shouldFollow(false, true, 8), "false");
        t("太近 -> 不跟", !Social.shouldFollow(true, true, 3), "false");
        t("太远 -> 不跟", !Social.shouldFollow(true, true, 20), "false");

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
