package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwCodecSupport.*;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol;

final class OpenAiInboundCodec implements GwInboundCodec {
    static final OpenAiInboundCodec INSTANCE = new OpenAiInboundCodec();

    private OpenAiInboundCodec() {}

    @Override public Protocol protocol() { return Protocol.OPENAI; }

    @Override
    public CanonicalChatRequest decodeChat(JsonObject body, String modelCode, boolean stream) {
        JsonArray rawMessages = body.getJsonArray("messages");
        if (rawMessages == null || rawMessages.isEmpty()) {
            throw new GwProtocolException(400, "INVALID_REQUEST", "messages must be a non-empty array");
        }
        var systemParts = new ArrayList<ContentPart>();
        var messages = new ArrayList<Message>();
        var toolNames = new HashMap<String, String>();
        for (Object item : rawMessages) {
            if (!(item instanceof JsonObject msg)) {
                throw new GwProtocolException(400, "INVALID_REQUEST", "Each message must be an object");
            }
            String role = msg.getString("role", "");
            switch (role) {
                case "system", "developer" -> {
                    String text = extractText(msg.getValue("content"));
                    if (!text.isEmpty()) systemParts.add(new TextPart(text));
                }
                case "user" -> messages.add(new Message(Role.USER, decodeUserContent(msg.getValue("content"))));
                case "assistant" -> {
                    var parts = new ArrayList<ContentPart>();
                    String reasoning = msg.getString("reasoning_content");
                    if (reasoning != null && !reasoning.isEmpty()) parts.add(new ThinkingPart(reasoning, null));
                    String text = extractText(msg.getValue("content"));
                    if (!text.isEmpty()) parts.add(new TextPart(text));
                    JsonArray toolCalls = msg.getJsonArray("tool_calls");
                    if (toolCalls != null) {
                        for (Object tcObj : toolCalls) {
                            if (!(tcObj instanceof JsonObject tc)) continue;
                            JsonObject fn = tc.getJsonObject("function", new JsonObject());
                            String callId = tc.getString("id", "");
                            String name = fn.getString("name", "");
                            String args = fn.getString("arguments", "{}");
                            if (!callId.isEmpty() && !name.isEmpty()) toolNames.put(callId, name);
                            parts.add(new ToolCallPart(callId, name, args));
                        }
                    }
                    messages.add(new Message(Role.ASSISTANT, List.copyOf(parts)));
                }
                case "tool" -> {
                    String callId = msg.getString("tool_call_id", "");
                    String name = toolNames.getOrDefault(callId, msg.getString("name", ""));
                    if (name.isEmpty()) name = "unknown";
                    String content = extractText(msg.getValue("content"));
                    messages.add(new Message(Role.TOOL, List.of(new ToolResultPart(callId, name, content, false))));
                }
                default -> throw new GwProtocolException(400, "INVALID_REQUEST", "Unsupported message role: " + role);
            }
        }
        var tools = new ArrayList<ToolDefinition>();
        JsonArray rawTools = body.getJsonArray("tools");
        if (rawTools != null) {
            for (Object tObj : rawTools) {
                if (!(tObj instanceof JsonObject t)) continue;
                JsonObject fn = t.getJsonObject("function", t);
                tools.add(new ToolDefinition(fn.getString("name", ""), fn.getString("description", ""),
                        fn.getJsonObject("parameters", new JsonObject())));
            }
        }
        ToolChoice toolChoice = decodeToolChoice(body.getValue("tool_choice"));
        Integer maxTokens = intOrNull(body, "max_tokens");
        if (maxTokens == null) maxTokens = intOrNull(body, "max_completion_tokens");
        ResponseFormat responseFormat = decodeResponseFormat(body.getJsonObject("response_format"));
        return new CanonicalChatRequest(modelCode, stream, List.copyOf(systemParts), List.copyOf(messages),
                List.copyOf(tools), toolChoice, maxTokens, doubleOrNull(body, "temperature"),
                doubleOrNull(body, "top_p"), stringList(body.getValue("stop")), responseFormat);
    }

    private static List<ContentPart> decodeUserContent(Object content) {
        if (content instanceof String text) return List.of(new TextPart(text));
        if (content instanceof JsonArray array) {
            var parts = new ArrayList<ContentPart>(array.size());
            for (Object item : array) {
                if (!(item instanceof JsonObject obj)) continue;
                String type = obj.getString("type", "text");
                if ("text".equals(type)) {
                    String text = obj.getString("text");
                    if (text != null) parts.add(new TextPart(text));
                } else if ("image_url".equals(type)) {
                    Object imgVal = obj.getValue("image_url");
                    String url = imgVal instanceof JsonObject imgObj ? imgObj.getString("url")
                            : imgVal instanceof String s ? s : null;
                    parts.add(parseImageUrl(url));
                } else {
                    throw new GwProtocolException(400, "INVALID_REQUEST", "Unsupported user content part type: " + type);
                }
            }
            return List.copyOf(parts);
        }
        return List.of(new TextPart(extractText(content)));
    }

    private static ToolChoice decodeToolChoice(Object raw) {
        if (raw instanceof String s) {
            return switch (s) {
                case "none" -> new ToolChoice(ToolChoiceType.NONE, null);
                case "required" -> new ToolChoice(ToolChoiceType.REQUIRED, null);
                default -> new ToolChoice(ToolChoiceType.AUTO, null);
            };
        }
        if (raw instanceof JsonObject obj) {
            String type = obj.getString("type", "");
            if ("function".equals(type)) {
                String name = obj.getJsonObject("function", new JsonObject()).getString("name");
                if (name != null && !name.isEmpty()) return new ToolChoice(ToolChoiceType.SPECIFIC, name);
            }
        }
        return null;
    }

    private static ResponseFormat decodeResponseFormat(JsonObject rf) {
        if (rf == null) return null;
        String type = rf.getString("type", "text");
        return switch (type) {
            case "json_object" -> new ResponseFormat(ResponseFormatType.JSON_OBJECT, null, null);
            case "json_schema" -> {
                JsonObject js = rf.getJsonObject("json_schema", new JsonObject());
                yield new ResponseFormat(ResponseFormatType.JSON_SCHEMA, js.getString("name"), js.getJsonObject("schema"));
            }
            default -> new ResponseFormat(ResponseFormatType.TEXT, null, null);
        };
    }

    @Override
    public JsonObject encodeChatResponse(CanonicalChatResponse response, String inboundModel) {
        String id = response.id() == null || response.id().isBlank() ? "chatcmpl-" + UUID.randomUUID() : response.id();
        String reasoning = joinThinkingParts(response.parts());
        String text = joinTextParts(response.parts());
        var toolCalls = new JsonArray();
        for (ContentPart part : response.parts()) {
            if (part instanceof ToolCallPart tc) {
                toolCalls.add(new JsonObject().put("id", tc.callId()).put("type", "function")
                        .put("function", new JsonObject().put("name", tc.name())
                                .put("arguments", tc.argumentsJson() == null ? "{}" : tc.argumentsJson())));
            }
        }
        var message = new JsonObject().put("role", "assistant");
        if (!toolCalls.isEmpty() && text.isEmpty()) message.putNull("content");
        else message.put("content", text);
        if (!reasoning.isEmpty()) message.put("reasoning_content", reasoning);
        if (!toolCalls.isEmpty()) message.put("tool_calls", toolCalls);
        var choice = new JsonObject().put("index", 0).put("message", message)
                .put("finish_reason", mapFinishReason(response.finishReason()));
        var result = new JsonObject().put("id", id).put("object", "chat.completion")
                .put("created", Instant.now().getEpochSecond()).put("model", inboundModel)
                .put("choices", new JsonArray().add(choice));
        if (response.usage() != null) result.put("usage", encodeUsage(response.usage()));
        return result;
    }

    static String mapFinishReason(FinishReason reason) {
        if (reason == null) return "stop";
        return switch (reason) {
            case STOP -> "stop";
            case LENGTH -> "length";
            case TOOL_CALLS -> "tool_calls";
            case CONTENT_FILTER -> "content_filter";
        };
    }

    static JsonObject encodeUsage(CanonicalUsage u) {
        long prompt = u.promptTokensIncludingCache();
        long completion = u.outputTokensIncludingReasoning();
        var json = new JsonObject().put("prompt_tokens", prompt)
                .put("completion_tokens", completion).put("total_tokens", prompt + completion);
        if (u.reasoningTokens() > 0) {
            json.put("completion_tokens_details", new JsonObject().put("reasoning_tokens", u.reasoningTokens()));
        }
        if (u.cacheReadTokens() > 0) {
            json.put("prompt_tokens_details", new JsonObject().put("cached_tokens", u.cacheReadTokens()));
        }
        return json;
    }

    @Override
    public CanonicalEmbeddingRequest decodeEmbedding(JsonObject body, String modelCode) {
        Object input = body.getValue("input");
        var inputs = new ArrayList<String>();
        if (input instanceof String s) {
            inputs.add(s);
        } else if (input instanceof JsonArray arr) {
            for (Object item : arr) {
                if (item instanceof String s) inputs.add(s);
                else throw new GwProtocolException(400, "INVALID_REQUEST", "Embedding input array must contain strings");
            }
        }
        if (inputs.isEmpty()) throw new GwProtocolException(400, "INVALID_REQUEST", "input is required for embeddings");
        return new CanonicalEmbeddingRequest(modelCode, List.copyOf(inputs),
                intOrNull(body, "dimensions"), body.getString("encoding_format"));
    }

    @Override
    public JsonObject encodeEmbeddingResponse(CanonicalEmbeddingResponse response, String inboundModel) {
        var data = new JsonArray();
        List<List<Double>> list = response.embeddings();
        for (int i = 0; i < list.size(); i++) {
            data.add(new JsonObject().put("object", "embedding").put("index", i)
                    .put("embedding", new JsonArray(list.get(i))));
        }
        CanonicalUsage u = response.usage() == null ? CanonicalUsage.ZERO : response.usage();
        JsonObject usage = encodeUsage(u);
        usage.remove("completion_tokens");
        usage.remove("completion_tokens_details");
        usage.put("total_tokens", u.promptTokensIncludingCache());
        return new JsonObject().put("object", "list").put("data", data).put("model", inboundModel)
                .put("usage", usage);
    }

    @Override
    public CanonicalImageRequest decodeImage(JsonObject body, String modelCode) {
        String prompt = body.getString("prompt");
        if (prompt == null || prompt.isBlank()) {
            throw new GwProtocolException(400, "INVALID_REQUEST", "prompt is required for image generation");
        }
        Integer nVal = intOrNull(body, "n");
        int n = nVal == null ? 1 : Math.max(1, nVal);
        return new CanonicalImageRequest(modelCode, prompt, n, body.getString("size"),
                body.getString("quality"), body.getString("response_format", "b64_json"));
    }

    @Override
    public JsonObject encodeImageResponse(CanonicalImageResponse response, String inboundModel) {
        var data = new JsonArray();
        for (ImageData img : response.images()) {
            var item = new JsonObject();
            if (img.base64Json() != null) item.put("b64_json", img.base64Json());
            if (img.url() != null) item.put("url", img.url());
            if (img.revisedPrompt() != null) item.put("revised_prompt", img.revisedPrompt());
            data.add(item);
        }
        return new JsonObject().put("created", response.created()).put("data", data);
    }
}
