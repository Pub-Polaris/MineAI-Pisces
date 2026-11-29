package com.dshmc.brain;

/**
 * 陪伴第一课：注意到人。
 *
 * 纯函数，决定"看到他之后该做什么"——**不写台词、不做表情**，只做可观察行为：
 *   · 注意到（转头/身体朝向）；
 *   · 靠近（久别重逢/第一次见面）；
 *   · 或者**不理**（她自己手上有事——自主性比讨好更像人）。
 *
 * 参数都从 BrainRunner 的世界状态来，便于离线单测。
 */
public final class Social {

    private Social() {}

    /** 对玩家的反应 */
    public enum Reaction {
        /** 没注意到 */
        NONE,
        /** 注意到并看向他 */
        LOOK,
        /** 走过去 */
        APPROACH
    }

    /** 注意到人的距离（格） */
    public static final double NOTICE_DIST = 16.0;
    /** 靠近后停下的距离（格） */
    public static final double NEAR_DIST = 3.0;

    /**
     * @param playerDist    最近玩家距离（>NOTICE_DIST 视为没看见；没有玩家传 999）
     * @param hasOwnBusiness 她手上有没有自己的事（有执念/正在做正事）→ 有的话先做完
     * @param sinceSeenSec  距离上次见到这个玩家多少秒（第一次见面传 -1）
     * @param idle          她当前是否闲着（待机/闲逛）
     */
    public static Reaction decide(double playerDist, boolean hasOwnBusiness,
                                  long sinceSeenSec, boolean idle) {
        if (playerDist > NOTICE_DIST) return Reaction.NONE;
        // 有正事且人不近：理都不理（这是"自主"，不是冷漠）
        if (hasOwnBusiness && playerDist > NEAR_DIST) return Reaction.NONE;
        // 人已经到跟前：至少看一眼
        if (playerDist <= NEAR_DIST) return Reaction.LOOK;
        // 久别/初遇 + 自己闲着：走过去
        if (idle && (sinceSeenSec < 0 || sinceSeenSec > 300)) return Reaction.APPROACH;
        return idle ? Reaction.LOOK : Reaction.NONE;
    }

    /** 给日志/trace 用的稳定字符串 */
    public static String name(Reaction r) {
        return switch (r) {
            case NONE -> "none";
            case LOOK -> "look";
            case APPROACH -> "approach";
        };
    }
}
