import com.dshmc.brain.LLMProtocol;

/** LLM 协议适配单测（双协议，不联网）。 */
public final class LLMProtocolTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        // Style
        t("style responses", LLMProtocol.Style.parse("responses") == LLMProtocol.Style.RESPONSES, "");
        t("style completions", LLMProtocol.Style.parse("completions") == LLMProtocol.Style.COMPLETIONS, "");
        t("style 默认", LLMProtocol.Style.parse("nonsense") == LLMProtocol.Style.COMPLETIONS, "");
        t("responses path", "/responses".equals(LLMProtocol.Style.RESPONSES.path()), "");
        t("completions path", "/chat/completions".equals(LLMProtocol.Style.COMPLETIONS.path()), "");

        String chat = LLMProtocol.buildBody(LLMProtocol.Style.COMPLETIONS, "m", "sys",
                "hi \"quoted\"\n2", 30);
        t("completions 请求体", chat.contains("\"messages\"") && chat.contains("\"max_tokens\":30")
                && chat.contains("hi \\\"quoted\\\"\\n2"), chat);

        String resp = LLMProtocol.buildBody(LLMProtocol.Style.RESPONSES, "m", "sys", "hi", 30);
        t("responses 请求体", resp.contains("\"instructions\"") && resp.contains("\"input\"")
                && resp.contains("input_text") && resp.contains("max_output_tokens"), resp);

        t("解析 completions", "你好呀".equals(LLMProtocol.parseReply(
                LLMProtocol.Style.COMPLETIONS,
                "{\"choices\":[{\"message\":{\"content\":\"你好呀\"}}]}")), "");
        t("解析 responses(output_text)", "晚上好".equals(LLMProtocol.parseReply(
                LLMProtocol.Style.RESPONSES, "{\"output_text\":\"晚上好\"}")), "");
        t("解析 responses(output)", "在呢".equals(LLMProtocol.parseReply(
                LLMProtocol.Style.RESPONSES,
                "{\"output\":[{\"content\":[{\"type\":\"output_text\",\"text\":\"在呢\"}]}]}")), "");
        t("坏 JSON 返回 null", LLMProtocol.parseReply(
                LLMProtocol.Style.COMPLETIONS, "{oops") == null, "");

        t("解析模型列表 data[].id", String.join(",", LLMProtocol.parseModels(
                "{\"data\":[{\"id\":\"deepseek-v4.1-flash\"},{\"id\":\"deepseek-v4-pro\"}]}"))
                .equals("deepseek-v4.1-flash,deepseek-v4-pro"), "");
        t("空模型列表", LLMProtocol.parseModels("{\"data\":[]}").isEmpty(), "");

        t("clean 去引号", "天黑了".equals(LLMProtocol.clean("\"天黑了\"", 24)), "");
        t("clean 取第一行", "嗯".equals(LLMProtocol.clean("嗯\n第二行", 24)), "");
        t("clean 截断", LLMProtocol.clean("abcdefghij", 4).length() == 4, "");
        t("clean 空返回 null", LLMProtocol.clean("   \n", 10) == null, "");

        System.out.println("\n  LLMProtocol: " + pass + " passed / " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static void t(String name, boolean cond, String detail) {
        if (cond) pass++;
        else {
            fail++;
            System.out.println("    FAIL " + name + (detail.isBlank() ? "" : "  (" + detail + ")"));
        }
    }

    private LLMProtocolTest() {}
}
