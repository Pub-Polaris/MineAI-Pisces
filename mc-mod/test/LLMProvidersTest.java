import com.dshmc.brain.LLMProtocol;
import com.dshmc.brain.LLMProviders;

/** 供应商预设单测（对照 TLM 列表 + Unsloth）。 */
public final class LLMProvidersTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        String[] ids = {"deepseek", "aliyun", "siliconflow", "doubao", "zhipu", "minimax",
                "kimi", "gemini", "grok", "openrouter", "player2", "openai", "unsloth", "custom"};
        for (String id : ids) {
            LLMProviders.Preset p = LLMProviders.get(id);
            t("预设存在 " + id, id.equals(p.id()), p.id());
        }

        LLMProviders.Preset deepseek = LLMProviders.get("deepseek");
        t("deepseek 走 completions",
                deepseek.defaultStyle() == LLMProtocol.Style.COMPLETIONS, "");
        t("deepseek endpoint", "https://api.deepseek.com/chat/completions".equals(
                LLMProviders.endpoint(deepseek, deepseek.defaultStyle())),
                LLMProviders.endpoint(deepseek, deepseek.defaultStyle()));

        LLMProviders.Preset unsloth = LLMProviders.get("unsloth");
        t("unsloth 走 responses",
                unsloth.defaultStyle() == LLMProtocol.Style.RESPONSES, "");
        t("unsloth endpoint", "http://127.0.0.1:18080/v1/responses".equals(
                LLMProviders.endpoint(unsloth, unsloth.defaultStyle())),
                LLMProviders.endpoint(unsloth, unsloth.defaultStyle()));

        LLMProviders.Preset openai = LLMProviders.get("openai");
        t("openai 默认 responses", openai.defaultStyle() == LLMProtocol.Style.RESPONSES, "");

        LLMProviders.Preset player2 = LLMProviders.get("player2");
        t("player2 带 game-key", "MineAI-Pisces".equals(
                player2.extraHeaders().get("player2-game-key")), "");
        t("openrouter 带 referer", LLMProviders.get("openrouter")
                .extraHeaders().containsKey("HTTP-Referer"), "");

        t("未知 id 回退 custom", "custom".equals(LLMProviders.get("nope").id()), "");
        t("custom endpoint 拼接", "http://x/v1/chat/completions".equals(
                LLMProviders.endpoint(new LLMProviders.Preset("custom", "http://x/v1",
                        LLMProtocol.Style.COMPLETIONS, java.util.List.of("m"),
                        java.util.Map.of()), LLMProtocol.Style.COMPLETIONS)), "");

        System.out.println("\n  LLMProviders: " + pass + " passed / " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static void t(String name, boolean cond, String detail) {
        if (cond) pass++;
        else {
            fail++;
            System.out.println("    FAIL " + name + (detail.isBlank() ? "" : "  (" + detail + ")"));
        }
    }

    private LLMProvidersTest() {}
}
