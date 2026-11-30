package com.dshmc.brain;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 供应商预设（参考 Touhou Little Maid 的 `DefaultLLMSite` 列表思路，MIT）。
 *
 * 每个预设 = 名字 + baseUrl + 默认协议 + 常用模型 + 额外 header：
 *   · 国产/第三方基本都走 OpenAI 兼容 **Chat Completions**；
 *   · OpenAI 与 **Unsloth（本地 /v1/responses）** 走 Responses API；
 *   · provider=custom 时用配置里的 baseUrl（默认 completions）。
 *
 * 纯数据 + 纯函数，便于离线单测。
 */
public final class LLMProviders {

    private LLMProviders() {}

    public record Preset(String id, String baseUrl, LLMProtocol.Style defaultStyle,
                         List<String> models, Map<String, String> extraHeaders) {}

    private static final Map<String, Preset> PRESETS = new LinkedHashMap<>();

    static {
        add("deepseek", "https://api.deepseek.com", LLMProtocol.Style.COMPLETIONS, Map.of(),
                "deepseek-v4.1-flash", "deepseek-v4-pro");
        add("aliyun", "https://dashscope.aliyuncs.com/compatible-mode/v1",
                LLMProtocol.Style.COMPLETIONS, Map.of(),
                "qwen3-max", "qwen3.5-plus", "qwen3.5-flash");
        add("siliconflow", "https://api.siliconflow.cn/v1", LLMProtocol.Style.COMPLETIONS, Map.of(),
                "Pro/MiniMaxAI/MiniMax-M2.5", "Pro/zai-org/GLM-5",
                "Pro/moonshotai/Kimi-K2.5", "Pro/deepseek-ai/DeepSeek-V3.2",
                "Qwen/Qwen3.5-397B-A17B");
        add("doubao", "https://ark.cn-beijing.volces.com/api/v3",
                LLMProtocol.Style.COMPLETIONS, Map.of(),
                "doubao-seed-2-0-pro-260215", "doubao-seed-2-0-lite-260215",
                "doubao-seed-2-0-mini-260215");
        add("zhipu", "https://open.bigmodel.cn/api/paas/v4",
                LLMProtocol.Style.COMPLETIONS, Map.of(),
                "glm-5", "glm-5-turbo", "glm-4.7", "glm-4.6");
        add("minimax", "https://api.minimaxi.com/v1", LLMProtocol.Style.COMPLETIONS, Map.of(),
                "MiniMax-M2.7", "MiniMax-M2.7-highspeed", "MiniMax-M2.5",
                "MiniMax-M2.5-highspeed");
        add("kimi", "https://api.moonshot.cn/v1", LLMProtocol.Style.COMPLETIONS, Map.of(),
                "kimi-k2.5", "kimi-k2-turbo-preview");
        add("gemini", "https://generativelanguage.googleapis.com/v1beta/openai",
                LLMProtocol.Style.COMPLETIONS, Map.of(),
                "gemini-3.1-pro-preview", "gemini-3-flash-preview",
                "gemini-3.1-flash-lite-preview");
        add("grok", "https://api.x.ai/v1", LLMProtocol.Style.COMPLETIONS, Map.of(),
                "grok-4.20-0309-non-reasoning", "grok-4-1-fast-non-reasoning");
        add("openrouter", "https://openrouter.ai/api/v1", LLMProtocol.Style.COMPLETIONS,
                Map.of("HTTP-Referer", "https://github.com/Pub-Polaris/MineAI-Pisces",
                        "X-OpenRouter-Title", "MineAI Pisces (Minecraft)"),
                "xiaomi/mimo-v2-flash", "google/gemini-3-flash-preview",
                "x-ai/grok-4.1-fast");
        add("player2", "http://127.0.0.1:4315/v1", LLMProtocol.Style.COMPLETIONS,
                Map.of("player2-game-key", "MineAI-Pisces"), "default");
        add("openai", "https://api.openai.com/v1", LLMProtocol.Style.RESPONSES, Map.of(),
                "gpt-5.1", "gpt-5.1-mini", "gpt-4.1-mini");
        // 🔴 Unsloth / llama-server 的本地端点：直接用 /v1/responses（用户要求）
        add("unsloth", "http://127.0.0.1:18080/v1", LLMProtocol.Style.RESPONSES, Map.of(),
                "local-model", "gemma4-12b", "nemotron-3.5-bolt-e4b");
        add("custom", "", LLMProtocol.Style.COMPLETIONS, Map.of(), "custom-model");
    }

    private static void add(String id, String baseUrl, LLMProtocol.Style style,
                            Map<String, String> headers, String... models) {
        // 🔴 不使用内置模型列表：模型一律从供应商 /models 现拉（用户要求"不用任何兜底"）
        PRESETS.put(id, new Preset(id, baseUrl, style, List.of(), headers));
    }

    public static Preset get(String id) {
        if (id == null || id.isBlank()) return PRESETS.get("deepseek");
        Preset p = PRESETS.get(id.trim().toLowerCase(java.util.Locale.ROOT));
        return p == null ? PRESETS.get("custom") : p;
    }

    public static List<String> ids() {
        return List.copyOf(PRESETS.keySet());
    }

    /** 拼完整 URL：base 去尾斜杠 + 协议路径 */
    public static String endpoint(Preset p, LLMProtocol.Style style) {
        String base = p == null || p.baseUrl() == null ? "" : p.baseUrl().trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + style.path();
    }
}
