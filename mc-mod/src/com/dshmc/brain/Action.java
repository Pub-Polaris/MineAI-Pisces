package com.dshmc.brain;

import java.util.function.Function;

/**
 * 动作：决策机算出来的"下一步做什么"。
 *
 * 用一个 record 覆盖所有类型（Java 没有 JS 那种动态对象），
 * 不用到的字段就是 null/0。执行层（BrainRunner）按 type 分派。
 */
public record Action(String type, String kind, int count, String item,
                     Double x, Double z, String reason, double dist) {

    /* --------------------------------------------------------- 工厂 --- */

    public static Action gather(String kind, int count) {
        return new Action("GATHER", kind, count, null, null, null, null, 0);
    }

    public static Action craft(String item, int count) {
        return new Action("CRAFT", null, count, item, null, null, null, 0);
    }

    public static Action eat() {
        return new Action("EAT", null, 0, null, null, null, null, 0);
    }

    public static Action hunt() {
        return new Action("HUNT", null, 0, null, null, null, null, 0);
    }

    public static Action attack() {
        return new Action("ATTACK", null, 0, null, null, null, null, 0);
    }

    public static Action smelt() {
        return new Action("SMELT", null, 0, null, null, null, null, 0);
    }

    /** 跟玩家走一段 */
    public static Action followCasual() {
        return new Action("FOLLOW_CASUAL", null, 0, null, null, null, null, 0);
    }

    /** 在玩家旁边坐下/蹲着 */
    public static Action sitWith() {
        return new Action("SIT_WITH", null, 0, null, null, null, null, 0);
    }

    /** 把刚挖到的东西拿给玩家看 */
    public static Action showItem() {
        return new Action("SHOW_ITEM", null, 0, null, null, null, null, 0);
    }

    /** 看向玩家（陪伴第一课：注意到人） */
    public static Action lookPlayer() {
        return new Action("LOOK_PLAYER", null, 0, null, null, null, null, 0);
    }

    /** 走向玩家 */
    public static Action approachPlayer() {
        return new Action("APPROACH_PLAYER", null, 0, null, null, null, null, 0);
    }

    /** 睡觉（夜里找床躺下） */
    public static Action sleep() {
        return new Action("SLEEP", null, 0, null, null, null, null, 0);
    }

    /** 存箱（把多余资源放进最近容器） */
    public static Action shelter() {
        return new Action("SHELTER", null, 0, null, null, null, "night", 0);
    }

    /**
     * 夜间最小掩体（防幻翼）：有顶位置 / 挖土坡壁龛 / 4 格临时掩体。
     * 与手动调试的 SHELTER（完整围合）分开：用户口径不自动盖房。
     */
    public static Action nightShelter() {
        return new Action("NIGHT_SHELTER", null, 0, null, null, null, "night", 0);
    }

    public static Action mine(String item, int count) {
        return new Action("MINE", null, count, item, null, null, null, 0);
    }

    /** 自动盖小屋（白天、材料够、家附近没房子时） */
    public static Action buildHome() {
        return new Action("BUILD_HOME", null, 0, null, null, null, "home", 0);
    }

    /** 帮玩家打靠近他的怪 */
    public static Action assist() {
        return new Action("ASSIST", null, 0, null, null, null, "assist", 0);
    }

    /** 烤肉/烧矿（复用 Smelt 状态机） */
    public static Action cook() {
        return new Action("COOK", null, 0, null, null, null, "cook", 0);
    }

    /** 人类式露天基地：箱子/熔炉/床/工作台/篝火 */
    public static Action camp() {
        return new Action("CAMP", null, 0, null, null, null, "camp", 0);
    }

    /** 给家里点火把（夜间维护） */
    public static Action lightHome() {
        return new Action("LIGHT", null, 0, null, null, null, "home", 0);
    }

    public static Action farm() {
        return new Action("FARM", null, 0, null, null, null, "看田", 0);
    }

    public static Action store() {
        return new Action("STORE", null, 0, null, null, null, null, 0);
    }

    /** 放方块（item 是方块物品的 bare id） */
    public static Action place(String block) {
        return new Action("PLACE", null, 1, block, null, null, null, 0);
    }

    public static Action followPlayer() {
        return new Action("FOLLOW_PLAYER", null, 0, null, null, null, null, 0);
    }

    public static Action wander() {
        return new Action("WANDER", null, 0, null, null, null, null, 0);
    }

    public static Action idle() {
        return new Action("IDLE", null, 0, null, null, null, null, 0);
    }

    public static Action gotoPos(double x, double z, String reason) {
        return new Action("GOTO", null, 0, null, x, z, reason, 0);
    }

    public static Action escalate(String reason) {
        return new Action("ESCALATE", null, 0, null, null, null, reason, 0);
    }

    /** 反射用：停下 */
    public static Action stop(String reason) {
        return new Action("STOP", null, 0, null, null, null, reason, 0);
    }

    /** 反射用：往上跳（溺水） */
    public static Action jump(String reason) {
        return new Action("JUMP", null, 0, null, null, null, reason, 0);
    }

    /** 反射用：离开（岩浆） */
    public static Action moveAway(double dist, String reason) {
        return new Action("MOVE_AWAY", null, 0, null, null, null, reason, dist);
    }

    /** 反射用：逃跑 */
    public static Action flee(String reason) {
        return new Action("FLEE", null, 0, null, null, null, reason, 0);
    }

    /** 反射动作 → 执行层动作（对应 JS 的 REFLEX_TO_ACTION） */
    public static Action fromReflex(Action reflex) {
        String reason = reflex.reason();
        return switch (reflex.type()) {
            case "STOP" -> idle();          // 停手就是不再动
            case "JUMP" -> new Action("SURFACE", null, 0, null, null, null, reason, 0);
            case "MOVE_AWAY" -> moveAway(reflex.dist() > 0 ? reflex.dist() : 8, reason);
            case "FLEE" -> flee(reason);
            case "EAT" -> eat();
            default -> idle();
        };
    }
}
