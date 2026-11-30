package com.dshmc.brain;

import java.util.Locale;

/**
 * 说话用的 LLM 协议（纯函数、无 Minecraft / 无 JSON 库依赖）。
 *
 * 支持两种（按供应商选择）：
 *   · COMPLETIONS —— OpenAI 兼容 Chat Completions（DeepSeek/阿里/SiliconFlow/豆包/智谱/
 *                    Kimi/MiniMax/Gemini/OpenRouter/Player2 等）
 *   · RESPONSES   —— OpenAI Responses API（OpenAI 以及 Unsloth 的 /v1/responses 端点）
 *
 * 这里只做"请求体 / 响应体"的构造与解析；HTTP/冷却/线程在 bridge/Say.java。
 */
public final class LLMProtocol {

    private LLMProtocol() {}

    public enum Style {
        COMPLETIONS, RESPONSES;

        public static Style parse(String s) {
            if (s == null) return COMPLETIONS;
            return switch (s.trim().toLowerCase(Locale.ROOT)) {
                case "responses", "responses_api", "response" -> RESPONSES;
                default -> COMPLETIONS;
            };
        }

        /** 路径（拼在 baseUrl 后面） */
        public String path() {
            return this == RESPONSES ? "/responses" : "/chat/completions";
        }

        public String id() {
            return this == RESPONSES ? "responses" : "completions";
        }
    }

    /** 请求体 JSON */
    public static String buildBody(Style style, String model, String instructions,
                                   String input, int maxTokens) {
        String m = esc(model == null || model.isBlank() ? "gpt-4o-mini" : model);
        String sys = esc(instructions == null ? "" : instructions);
        String u = esc(input == null ? "" : input);
        int n = Math.max(8, maxTokens);
        if (style == Style.RESPONSES) {
            return "{\"model\":\"" + m + "\",\"instructions\":\"" + sys + "\","
                    + "\"input\":[{\"role\":\"user\",\"content\":["
                    + "{\"type\":\"input_text\",\"text\":\"" + u + "\"}]}],"
                    + "\"max_output_tokens\":" + n + "}";
        }
        return "{\"model\":\"" + m + "\",\"messages\":["
                + "{\"role\":\"system\",\"content\":\"" + sys + "\"},"
                + "{\"role\":\"user\",\"content\":\"" + u + "\"}],"
                + "\"max_tokens\":" + n + ",\"temperature\":0.8}";
    }

    /** 解析响应里的第一段文本；失败返回 null */
    public static String parseReply(Style style, String json) {
        if (json == null || json.isBlank()) return null;
        try {
            if (style == Style.RESPONSES) {
                String direct = valueAfterKey(json, 0, "output_text");
                if (direct != null) return direct;
                int out = json.indexOf("\"output\"");
                if (out < 0) return null;
                return valueAfterKey(json, out, "text");
            }
            int msg = json.indexOf("\"message\"");
            if (msg < 0) return null;
            return valueAfterKey(json, msg, "content");
        } catch (Throwable t) {
            return null;
        }
    }

    /** 清理模型输出：第一行、去引号/代码块、截断；空返回 null */
    public static String clean(String raw, int maxChars) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.startsWith("```")) s = s.replace("```", "").trim();
        int nl = s.indexOf('\n');
        if (nl >= 0) s = s.substring(0, nl).trim();
        s = s.replaceAll("^[\"'“”「」]+|[\"'“”「」]+$", "").trim();
        if (maxChars > 0 && s.length() > maxChars) s = s.substring(0, maxChars);
        return s.isBlank() ? null : s;
    }

    /** 解析 /models 响应里的模型 id 列表（data[].id；也兼容顶层字符串数组） */
    public static java.util.List<String> parseModels(String json) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        if (json == null || json.isBlank()) return new java.util.ArrayList<>(out);
        int at = 0;
        while (true) {
            int i = json.indexOf("\"id\"", at);
            if (i < 0) break;
            int j = json.indexOf(':', i + 4);
            if (j < 0) break;
            int k = json.indexOf('"', j + 1);
            if (k < 0) break;
            String id = readString(json, k);
            if (id != null && !id.isBlank()) out.add(id);
            at = k + 1;
        }
        return new java.util.ArrayList<>(out);
    }

    /* ---------------------------------------------------------- 轻量 JSON --- */

    /** 从 from 之后找 "key" 后的第一个字符串值（跳过 [ { 标点） */
    private static String valueAfterKey(String json, int from, String key) {
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle, from);
        if (i < 0) return null;
        int j = json.indexOf(':', i + needle.length());
        if (j < 0) return null;
        j++;
        while (j < json.length()) {
            char c = json.charAt(j);
            if (c == '"') return readString(json, j);
            j++;
        }
        return null;
    }

    /** 读 JSON 字符串（处理转义） */
    private static String readString(String json, int quote) {
        StringBuilder sb = new StringBuilder();
        for (int i = quote + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\') {
                i++;
                if (i >= json.length()) break;
                char e = json.charAt(i);
                switch (e) {
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    case 'u' -> {
                        if (i + 4 < json.length()) {
                            try {
                                sb.append((char) Integer.parseInt(
                                        json.substring(i + 1, i + 5), 16));
                            } catch (NumberFormatException ignored) {
                            }
                            i += 4;
                        }
                    }
                    default -> sb.append(e);
                }
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "").replace("\t", " ");
    }
}
