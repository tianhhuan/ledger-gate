package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwCodecSupport.*;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol;

final class GeminiInboundCodec implements GwInboundCodec {
    static final GeminiInboundCodec INSTANCE = new GeminiInboundCodec();

    private GeminiInboundCodec() {}

    @Override public Protocol protocol() { return Protocol.GEMINI; }

    @Override
    public CanonicalChatRequest decodeChat(JsonObject body, String modelCode, boolean stream) {
        var systemParts = new ArrayList<ContentPart>();
        JsonObject sys = body.getJsonObject("systemInstruction");
        if (sys == null) sys = body.getJsonObject("system_instruction");
        if (sys != null) {
            JsonArray parts = sys.getJsonArray("parts");
            if (parts != null) {
                for (Object pObj : parts) {
                    if (pObj instanceof JsonObject p && p.getString("text") != null) {
                        systemParts.add(new TextPart(p.getString("text")));
                    }
                }
            }
        }
        JsonArray contents = body.getJsonArray("contents");
        if (contents == null || contents.isEmpty()) {
            throw new GwProtocolException(400, "INVALID_REQUEST", "contents must be a non-empty array");
        }
        var messages = new ArrayList<Message>();
        var lastCallByName = new HashMap<String, String>();
        int callSeq = 0;
        for (Object cObj : contents) {
            if (!(cObj instanceof JsonObject c)) continue;
            String role = c.getString("role", "user");
            JsonArray rawParts = c.getJsonArray("parts", new JsonArray());
            var regularParts = new ArrayList<ContentPart>();
            var toolResultParts = new ArrayList<ContentPart>();
            for (Object pObj : rawParts) {
                if (!(pObj instanceof JsonObject p)) continue;
                if (Boolean.TRUE.equals(p.getBoolean("thought")) && p.getString("text") != null) {
                    regularParts.add(new ThinkingPart(p.getString("text"), null));
                } else if (p.getString("text") != null) {
                    regularParts.add(new TextPart(p.getString("text")));
                } else if (p.containsKey("inlineData") || p.containsKey("inline_data")) {
                    JsonObject inline = p.containsKey("inlineData") ? p.getJsonObject("inlineData") : p.getJsonObject("inline_data");
                    regularParts.add(new ImagePart(inline.getString("mimeType", inline.getString("mime_type")),
                            inline.getString("data"), null));
                } else if (p.containsKey("functionCall") || p.containsKey("function_call")) {
                    JsonObject fc = p.containsKey("functionCall") ? p.getJsonObject("functionCall") : p.getJsonObject("function_call");
                    String name = fc.getString("name", "");
                    String callId = fc.getString("id");
                    if (callId == null || callId.isBlank()) callId = "call_" + (callSeq++);
                    if (!name.isEmpty()) lastCallByName.put(name, callId);
                    JsonObject args = fc.getJsonObject("args", new JsonObject());
                    regularParts.add(new ToolCallPart(callId, name, args.encode()));
                } else if (p.containsKey("functionResponse") || p.containsKey("function_response")) {
                    JsonObject fr = p.containsKey("functionResponse") ? p.getJsonObject("functionResponse") : p.getJsonObject("function_response");
                    String name = fr.getString("name", "unknown");
                    String callId = fr.getString("id");
                    if (callId == null || callId.isBlank()) callId = lastCallByName.getOrDefault(name, "call_" + name);
                    Object respVal = fr.getValue("response");
                    String text = respVal instanceof JsonObject respObj
                            ? (respObj.containsKey("content") && respObj.size() == 1
                                    ? extractText(respObj.getValue("content")) : respObj.encode())
                            : extractText(respVal);
                    toolResultParts.add(new ToolResultPart(callId, name, text, false));
                }
            }
            if (!toolResultParts.isEmpty()) messages.add(new Message(Role.TOOL, List.copyOf(toolResultParts)));
            if (!regularParts.isEmpty()) {
                Role r = "model".equals(role) ? Role.ASSISTANT : Role.USER;
                messages.add(new Message(r, List.copyOf(regularParts)));
            }
        }
        var tools = new ArrayList<ToolDefinition>();
        JsonArray rawTools = body.getJsonArray("tools");
        if (rawTools != null) {
            for (Object tObj : rawTools) {
                if (!(tObj instanceof JsonObject t)) continue;
                JsonArray decls = t.getJsonArray("functionDeclarations", new JsonArray());
                for (Object dObj : decls) {
                    if (!(dObj instanceof JsonObject d)) continue;
                    tools.add(new ToolDefinition(d.getString("name", ""), d.getString("description", ""),
                            d.getJsonObject("parameters", new JsonObject())));
                }
            }
        }
        ToolChoice toolChoice = decodeToolChoice(body.getJsonObject("toolConfig"));
        JsonObject genCfg = body.getJsonObject("generationConfig", new JsonObject());
        ResponseFormat rf = null;
        if ("application/json".equals(genCfg.getString("responseMimeType"))) {
            JsonObject schema = genCfg.getJsonObject("responseSchema");
            rf = schema != null ? new ResponseFormat(ResponseFormatType.JSON_SCHEMA, null, schema)
                    : new ResponseFormat(ResponseFormatType.JSON_OBJECT, null, null);
        }
        return new CanonicalChatRequest(modelCode, stream, List.copyOf(systemParts), List.copyOf(messages),
                List.copyOf(tools), toolChoice, intOrNull(genCfg, "maxOutputTokens"),
                doubleOrNull(genCfg, "temperature"), doubleOrNull(genCfg, "topP"),
                stringList(genCfg.getValue("stopSequences")), rf);
    }

    private static ToolChoice decodeToolChoice(JsonObject toolConfig) {
        if (toolConfig == null) return null;
        JsonObject fcc = toolConfig.getJsonObject("functionCallingConfig");
        if (fcc == null) return null;
        return switch (fcc.getString("mode", "AUTO")) {
            case "NONE" -> new ToolChoice(ToolChoiceType.NONE, null);
            case "ANY" -> {
                JsonArray allowed = fcc.getJsonArray("allowedFunctionNames");
                if (allowed != null && allowed.size() == 1) {
                    yield new ToolChoice(ToolChoiceType.SPECIFIC, allowed.getString(0));
                }
                yield new ToolChoice(ToolChoiceType.REQUIRED, null);
            }
            default -> new ToolChoice(ToolChoiceType.AUTO, null);
        };
    }

    @Override
    public JsonObject encodeChatResponse(CanonicalChatResponse response, String inboundModel) {
        var parts = new JsonArray();
        for (ContentPart part : response.parts()) {
            switch (part) {
                case ThinkingPart tp -> parts.add(new JsonObject().put("thought", true).put("text", tp.text()));
                case TextPart tp -> parts.add(new JsonObject().put("text", tp.text()));
                case ToolCallPart tc -> parts.add(new JsonObject().put("functionCall",
                        new JsonObject().put("name", tc.name()).put("args", parseJsonObject(tc.argumentsJson()))));
                default -> {}
            }
        }
        var candidate = new JsonObject().put("index", 0)
                .put("content", new JsonObject().put("role", "model").put("parts", parts))
                .put("finishReason", mapFinishReason(response.finishReason()));
        var result = new JsonObject().put("candidates", new JsonArray().add(candidate));
        if (response.usage() != null) result.put("usageMetadata", encodeUsage(response.usage()));
        return result;
    }

    static String mapFinishReason(FinishReason reason) {
        if (reason == null) return "STOP";
        return switch (reason) {
            case STOP, TOOL_CALLS -> "STOP";
            case LENGTH -> "MAX_TOKENS";
            case CONTENT_FILTER -> "SAFETY";
        };
    }

    static JsonObject encodeUsage(CanonicalUsage u) {
        var json = new JsonObject().put("promptTokenCount", u.promptTokensIncludingCache())
                .put("candidatesTokenCount", u.outputTokens())
                .put("totalTokenCount", u.promptTokensIncludingCache() + u.outputTokensIncludingReasoning());
        if (u.reasoningTokens() > 0) json.put("thoughtsTokenCount", u.reasoningTokens());
        if (u.cacheReadTokens() > 0) json.put("cachedContentTokenCount", u.cacheReadTokens());
        return json;
    }

    @Override
    public CanonicalEmbeddingRequest decodeEmbedding(JsonObject body, String modelCode) {
        JsonObject content = body.getJsonObject("content");
        if (content == null) throw new GwProtocolException(400, "INVALID_REQUEST", "content is required for embedContent");
        var sb = new StringBuilder();
        for (Object pObj : content.getJsonArray("parts", new JsonArray())) {
            if (pObj instanceof JsonObject p && p.getString("text") != null) sb.append(p.getString("text"));
        }
        if (sb.isEmpty()) throw new GwProtocolException(400, "INVALID_REQUEST", "content.parts[].text is required");
        return new CanonicalEmbeddingRequest(modelCode, List.of(sb.toString()),
                intOrNull(body, "outputDimensionality"), null);
    }

    @Override
    public JsonObject encodeEmbeddingResponse(CanonicalEmbeddingResponse response, String inboundModel) {
        List<Double> values = response.embeddings().isEmpty() ? List.of() : response.embeddings().getFirst();
        var result = new JsonObject().put("embedding", new JsonObject().put("values", new JsonArray(values)));
        if (response.usage() != null) result.put("usageMetadata", encodeUsage(response.usage()));
        return result;
    }
}
