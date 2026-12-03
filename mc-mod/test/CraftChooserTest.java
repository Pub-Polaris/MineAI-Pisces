package com.dshmc.bridge;

import java.util.LinkedHashMap;
import java.util.Map;

/** 审计 P0-1 回归：木板选择必须先看原木，不能被“数量多的异种木板”带偏。 */
public final class CraftChooserTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        try {
            // 审计实测反例：jungle_planks x2 + oak_log x2 → 必须选 oak_planks
            Map<String, Integer> logs = new LinkedHashMap<>();
            Map<String, Integer> planks = new LinkedHashMap<>();
            logs.put("oak", 2);
            planks.put("jungle_planks", 2);
            eq("A 木板 + B 原木 -> 按原木", "oak_planks", CraftChooser.choosePlanksType(logs, planks));

            // 没有原木才退回现有木板（数量最多）
            planks.put("oak_planks", 1);
            eq("无原木 -> 按木板数量", "jungle_planks",
                    CraftChooser.choosePlanksType(Map.of(), planks));

            // 原木种类按数量最多
            logs.put("acacia", 5);
            eq("原木最多 -> acacia", "acacia_planks", CraftChooser.choosePlanksType(logs, planks));

            // 空背包兜底
            eq("空 -> oak_planks", "oak_planks",
                    CraftChooser.choosePlanksType(Map.of(), Map.of()));
        } catch (Throwable t) {
            fail++;
            System.out.println("    FAIL 未捕获异常：" + t);
            t.printStackTrace();
        } finally {
            System.out.println("CraftChooser: " + pass + " passed / " + fail + " failed");
            if (fail > 0) System.exit(1);
        }
    }

    private static void eq(String name, String want, String got) {
        if (want.equals(got)) {
            pass++;
            System.out.println("    PASS " + name);
        } else {
            fail++;
            System.out.println("    FAIL " + name + "：want=" + want + " got=" + got);
        }
    }
}
