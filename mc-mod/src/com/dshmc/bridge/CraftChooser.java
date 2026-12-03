package com.dshmc.bridge;

import java.util.Map;

/**
 * 木板种类选择（纯函数，可单测）。
 *
 * 规则：**先按现有原木选**（原木最富余的种类）；没有原木才退回现有木板。
 * 反例（审计 P0-1）：背包有 jungle_planks x2 + oak_log x2 时，旧逻辑按木板数量选
 * jungle_planks，而 jungle_planks 配方要 jungle_log → 必失败、资源链死循环。
 */
public final class CraftChooser {

    private CraftChooser() {}

    /**
     * @param logs   木材种类（oak/acacia/...）→ 原木数量
     * @param planks 具体木板 id（oak_planks/...）→ 数量
     */
    public static String choosePlanksType(Map<String, Integer> logs, Map<String, Integer> planks) {
        String bestWood = null;
        int bestLog = 0;
        if (logs != null) {
            for (Map.Entry<String, Integer> e : logs.entrySet()) {
                int n = e.getValue() == null ? 0 : e.getValue();
                if (n > bestLog) {
                    bestLog = n;
                    bestWood = e.getKey();
                }
            }
        }
        if (bestWood != null && !bestWood.isBlank()) return bestWood + "_planks";

        String bestPlanks = null;
        int bestPlankCount = 0;
        if (planks != null) {
            for (Map.Entry<String, Integer> e : planks.entrySet()) {
                int n = e.getValue() == null ? 0 : e.getValue();
                if (n > bestPlankCount) {
                    bestPlankCount = n;
                    bestPlanks = e.getKey();
                }
            }
        }
        return bestPlanks != null && !bestPlanks.isBlank() ? bestPlanks : "oak_planks";
    }
}
