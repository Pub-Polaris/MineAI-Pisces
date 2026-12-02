package com.dshmc.brain;

/**
 * 陪伴第二课：一起做点"没用的事"。
 *
 * 仍然不写台词，只给可观察行为：
 *   · 他动 → 跟一段（保持距离，不贴脸）；
 *   · 他停久了 → 在旁边坐下/蹲着看他；
 *   · 自己刚挖到有意思的东西 → 拿去给他看。
 *
 * 纯函数，便于离线单测；BrainRunner 负责把世界状态喂进来。
 */
public final class Social {

    private Social() {}

    /** 对玩家的反应 */
    public enum Reaction {
        NONE,
        LOOK,
        APPROACH,
        /** 跟着走一段 */
        FOLLOW,
        /** 在附近坐下/蹲着陪 */
        SIT,
        /** 把刚挖到的东西拿给他看 */
        SHOW
    }

    public static final double NOTICE_DIST = 16.0;
    public static final double NEAR_DIST = 3.0;
    /** 跟随时保持的距离（格） */
    public static final double FOLLOW_GAP = 4.0;

    /** 玩家被怪打、她还有血 → 去帮忙（纯判据，可离线测） */
    public static boolean shouldAssist(double myHp, double playerHp,
                                       double distToPlayer, double hostileDist) {
        return myHp >= 12 && playerHp < 14
                && distToPlayer <= 16 && hostileDist <= 10;
    }

    /** 跟人时该不该跑（距离远就追） */
    public static boolean followSprint(double dist) {
        return dist >= 8 && dist <= 24;
    }

    /**
     * 自主性门：只有她闲着、玩家在动、距离超过 FOLLOW_GAP 时才跟。
     * 玩家站着不动/她正在做事 → 不跟，让她过自己的日子。
     * （2026-12-02 用户反馈：“完全只会跟着玩家，没有其他自主决定”）
     */
    public static boolean shouldFollow(boolean idle, boolean playerMoving, double dist) {
        return idle && playerMoving && dist > FOLLOW_GAP && dist <= NOTICE_DIST;
    }

    public static Reaction decide(double playerDist, boolean hasOwnBusiness,
                                  long sinceSeenSec, boolean idle) {
        if (playerDist > NOTICE_DIST) return Reaction.NONE;
        if (hasOwnBusiness && playerDist > NEAR_DIST) return Reaction.NONE;
        if (playerDist <= NEAR_DIST) return Reaction.LOOK;
        if (idle && (sinceSeenSec < 0 || sinceSeenSec > 300)) return Reaction.APPROACH;
        return idle ? Reaction.LOOK : Reaction.NONE;
    }

    /**
     * 已经注意到人之后的"一起"行为。
     *
     * @param playerMoving   他这一秒内动过没有
     * @param playerStillSec 他站着不动多久了（秒）
     * @param hasShowable    她身上有没有"刚挖到、想给他看"的东西
     */
    public static Reaction decideTogether(double playerDist, boolean hasOwnBusiness, boolean idle,
                                          boolean playerMoving, double playerStillSec,
                                          boolean hasShowable) {
        if (playerDist > NOTICE_DIST || !idle) return Reaction.NONE;
        if (hasShowable && playerDist <= 10) return Reaction.SHOW;
        if (!playerMoving && playerStillSec >= 8 && playerDist <= 6) return Reaction.SIT;
        if (playerMoving && !hasOwnBusiness && playerDist > FOLLOW_GAP
                && playerDist <= NOTICE_DIST) {
            return Reaction.FOLLOW;
        }
        return Reaction.NONE;
    }

    public static String name(Reaction r) {
        return switch (r) {
            case NONE -> "none";
            case LOOK -> "look";
            case APPROACH -> "approach";
            case FOLLOW -> "follow";
            case SIT -> "sit";
            case SHOW -> "show";
        };
    }
}
