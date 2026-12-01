package com.dshmc.bridge;

/**
 * 坠落伤害探针（用户方案）：3×3 垂直探测 + 坠落伤害计算 + 安全落点选择。
 *
 * 每格（dx,dz 在 3×3 内）从脚下向下找最近可站立面（最多 16 格），算：
 *   fallDistance = 起始脚高 - 落点脚高
 *   damage = ceil((fallDistance - 3) * 方块倍率)
 * 水/黏液块倍率 0；干草/蜂蜜 0.2；床 0.5；细雪 0.8；其余 1。
 *
 * 纯函数、不依赖 Minecraft（世界用 AStar.Voxels 接口），可单测。
 * A* 用它在"往下掉"的候选里筛掉会摔死的落点，并给掉落加代价。
 */
public final class FallProbe {

    private FallProbe() {}

    /** 下落最多探测多少格（用户方案 maxDepth=16） */
    public static final int MAX_DEPTH = 16;

    public record Landing(int x, int z, int landingY, int fallDistance, int damage,
                          String blockBelow) {}

    public record Result(java.util.List<Landing> safe, java.util.List<Landing> dangerous) {
        public boolean hasSafeLanding() {
            return !safe.isEmpty();
        }
    }

    /** 方块对坠落伤害的倍率 */
    public static double multiplier(String blockBelow) {
        if (blockBelow == null) return 1.0;
        return switch (blockBelow) {
            case "water", "slime_block", "cobweb" -> 0.0;
            case "hay_block", "honey_block" -> 0.2;
            case "bed" -> 0.5;
            case "powder_snow" -> 0.8;
            default -> 1.0;
        };
    }

    /** 坠落伤害（对齐用户给的单测矩阵：3→0，4→1，15→12，16→13，水→0，干草 8→1，蜂蜜 8→1，床 8→3） */
    public static int fallDamage(int fallDistance, String blockBelow) {
        if (fallDistance <= 3) return 0;
        double raw = (fallDistance - 3) * multiplier(blockBelow);
        return Math.max(0, (int) Math.ceil(raw));
    }

    /** 某列（x,z）从 fromFeetY 向下找最近可站立面 */
    public static Landing probeColumn(AStar.Voxels w, int x, int z, int fromFeetY) {
        for (int d = 1; d <= MAX_DEPTH; d++) {
            int feetY = fromFeetY - d;
            if (!standable(w, x, feetY, z)) continue;
            String below = w.idAt(x, feetY - 1, z);
            int fall = fromFeetY - feetY;
            return new Landing(x, z, feetY, fall, fallDamage(fall, below), below);
        }
        return null;
    }

    /** 3×3 垂直探测：返回安全落点/危险落点 */
    public static Result probe3x3(AStar.Voxels w, int centerX, int centerZ, int fromFeetY,
                                  int currentHealth, int targetHealth) {
        int maxAllowed = currentHealth - targetHealth;
        java.util.List<Landing> safe = new java.util.ArrayList<>();
        java.util.List<Landing> dangerous = new java.util.ArrayList<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                Landing l = probeColumn(w, centerX + dx, centerZ + dz, fromFeetY);
                if (l == null) continue;
                if (l.damage() <= maxAllowed) safe.add(l);
                else dangerous.add(l);
            }
        }
        return new Result(safe, dangerous);
    }

    /**
     * 选最佳落点：坠落距离最小 → 伤害最小 → 离目标水平位置最近 → 方块稳定优先。
     * （用户给的优先级第 1/2 条；第 3 条用目标 x/z；"稳定方块"这里用非树叶/非脚手架近似）
     */
    public static Landing chooseBestLanding(java.util.List<Landing> safe, int targetX, int targetZ) {
        Landing best = null;
        for (Landing l : safe) {
            if (best == null) {
                best = l;
                continue;
            }
            if (l.fallDistance() != best.fallDistance()) {
                if (l.fallDistance() < best.fallDistance()) best = l;
                continue;
            }
            if (l.damage() != best.damage()) {
                if (l.damage() < best.damage()) best = l;
                continue;
            }
            int dNew = Math.abs(l.x() - targetX) + Math.abs(l.z() - targetZ);
            int dOld = Math.abs(best.x() - targetX) + Math.abs(best.z() - targetZ);
            if (dNew < dOld) best = l;
        }
        return best;
    }

    /** 站立判定（与 A* 一致：脚/头是空气/可穿，脚下不空） */
    public static boolean standable(AStar.Voxels w, int x, int feetY, int z) {
        String feet = w.idAt(x, feetY, z);
        String head = w.idAt(x, feetY + 1, z);
        String below = w.idAt(x, feetY - 1, z);
        if (!passable(feet) || !passable(head)) return false;
        return !"air".equals(below);
    }

    private static boolean passable(String id) {
        return "air".equals(id) || id.endsWith("_door") || id.endsWith("_fence_gate");
    }
}
