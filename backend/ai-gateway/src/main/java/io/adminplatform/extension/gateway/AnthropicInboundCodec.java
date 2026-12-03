package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwCodecSupport.*;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol;

final class AnthropicInboundCodec implements GwInboundCodec {
    static final AnthropicInboundCodec INSTANCE = new AnthropicInboundCodec();

    private AnthropicInboundCodec() {}

    @Override public Protocol protocol() { return Protocol.ANTHROPIC; }

    @Override
    public CanonicalChatRequest decodeChat(JsonObject body, String modelCode, boolean stream) {
        var systemParts = new ArrayList<ContentPart>();
        Object rawSystem = body.getValue("system");
        if (rawSystem != null) {
            String text = extractText(rawSystem);
            if (!text.isEmpty()) systemParts.add(new TextPart(text));
        }
        JsonArray rawMessages = body.getJsonArray("messages");
        if (rawMessages == null || rawMessages.isEmpty()) {
            throw new GwProtocolException(400, "INVALID_REQUEST", "messages must be a non-empty array");
        }
        var messages = new ArrayList<Message>();
        var toolNames = new HashMap<String, String>();
        for (Object item : rawMessages) {
            if (!(item instanceof JsonObject msg)) {
                throw new GwProtocolException(400, "INVALID_REQUEST", "Each message must be an object");
            }
            String role = msg.getString("role", "");
            Object content = msg.getValue("content");
            switch (role) {
                case "user" -> {
                    if (content instanceof String text) {
                        messages.add(new Message(Role.USER, List.of(new TextPart(text))));
                    } else if (content instanceof JsonArray array) {
                        var userParts = new ArrayList<ContentPart>();
                        var toolParts = new ArrayList<ContentPart>();
                        for (Object partObj : array) {
                            if (!(partObj instanceof JsonObject part)) continue;
                            String type = part.getString("type", "text");
                            switch (type) {
                                case "text" -> {
                                    String text = part.getString("text");
                                    if (text != null) userParts.add(new TextPart(text));
                                }
                                case "image" -> {
                                    JsonObject source = part.getJsonObject("source", new JsonObject());
                                    String srcType = source.getString("type", "");
                                    if ("base64".equals(srcType)) {
                                        userParts.add(new ImagePart(source.getString("media_type"),
                                                source.getString("data"), null));
                                    } else if ("url".equals(srcType)) {
                                        userParts.add(parseImageUrl(source.getString("url")));
                                    } else {
                                        throw new GwProtocolException(400, "UNSUPPORTED_IMAGE_FORMAT",
                                                "Unsupported Anthropic image source type: " + srcType);
                                    }
                                }
                                case "tool_result" -> {
                                    String useId = part.getString("tool_use_id", "");
                                    String name = toolNames.getOrDefault(useId, "unknown");
                                    String text = extractText(part.getValue("content"));
                                    boolean isError = Boolean.TRUE.equals(part.getBoolean("is_error"));
                                    toolParts.add(new ToolResultPart(useId, name, text, isError));
                                }
                                default -> throw new GwProtocolException(400, "INVALID_REQUEST",
                                        "Unsupported Anthropic user content type: " + type);
                            }
                        }
                        if (!toolParts.isEmpty()) messages.add(new Message(Role.TOOL, List.copyOf(toolParts)));
                        if (!userParts.isEmpty()) messages.add(new Message(Role.USER, List.copyOf(userParts)));
                    }
                }
                case "assistant" -> {
                    if (content instanceof String text) {
                        messages.add(new Message(Role.ASSISTANT, List.of(new TextPart(text))));
                    } else if (content instanceof JsonArray array) {
                        var parts = new ArrayList<ContentPart>();
                        for (Object partObj : array) {
                            if (!(partObj instanceof JsonObject part)) continue;
                            String type = part.getString("type", "text");
                            switch (type) {
                                case "thinking" -> parts.add(new ThinkingPart(
                                        part.getString("thinking", ""), part.getString("signature")));
                                case "text" -> {
                                    String text = part.getString("text");
                                    if (text != null) parts.add(new TextPart(text));
                                }
                                case "tool_use" -> {
                                    String id = part.getString("id", "");
                                    String name = part.getString("name", "");
                                    JsonObject input = part.getJsonObject("input", new JsonObject());
                                    if (!id.isEmpty() && !name.isEmpty()) toolNames.put(id, name);
                                    parts.add(new ToolCallPart(id, name, input.encode()));
                                }
                                default -> {}
                            }
                        }
                        messages.add(new Message(Role.ASSISTANT, List.copyOf(parts)));
                    }
                }
                default -> throw new GwProtocolException(400, "INVALID_REQUEST", "Unsupported Anthropic role: " + role);
            }
        }
        var tools = new ArrayList<ToolDefinition>();
        JsonArray rawTools = body.getJsonArray("tools");
        if (rawTools != null) {
            for (Object tObj : rawTools) {
                if (!(tObj instanceof JsonObject t)) continue;
                tools.add(new ToolDefinition(t.getString("name", ""), t.getString("description", ""),
                        t.getJsonObject("input_schema", new JsonObject())));
            }
        }
        ToolChoice toolChoice = decodeToolChoice(body.getJsonObject("tool_choice"));
        return new CanonicalChatRequest(modelCode, stream, List.copyOf(systemParts), List.copyOf(messages),
                List.copyOf(tools), toolChoice, intOrNull(body, "max_tokens"),
                doubleOrNull(body, "temperature"), doubleOrNull(body, "top_p"),
                stringList(body.getValue("stop_sequences")), null);
    }

    private static ToolChoice decodeToolChoice(JsonObject tc) {
        if (tc == null) return null;
        return switch (tc.getString("type", "auto")) {
            case "none" -> new ToolChoice(ToolChoiceType.NONE, null);
            case "any" -> new ToolChoice(ToolChoiceType.REQUIRED, null);
            case "tool" -> new ToolChoice(ToolChoiceType.SPECIFIC, tc.getString("name"));
            default -> new ToolChoice(ToolChoiceType.AUTO, null);
        };
    }

    @Override
    public JsonObject encodeChatResponse(CanonicalChatResponse response, String inboundModel) {
        String id = response.id() == null || response.id().isBlank() ? "msg_" + UUID.randomUUID() : response.id();
        var content = new JsonArray();
        for (ContentPart part : response.parts()) {
            switch (part) {
                case ThinkingPart tp -> {
                    var block = new JsonObject().put("type", "thinking").put("thinking", tp.text());
                    if (tp.signature() != null) block.put("signature", tp.signature());
                    content.add(block);
                }
                case TextPart tp -> content.add(new JsonObject().put("type", "text").put("text", tp.text()));
                case ToolCallPart tc -> content.add(new JsonObject().put("type", "tool_use")
                        .put("id", tc.callId()).put("name", tc.name())
                        .put("input", parseJsonObject(tc.argumentsJson())));
                default -> {}
            }
        }
        CanonicalUsage u = response.usage() == null ? CanonicalUsage.ZERO : response.usage();
        return new JsonObject().put("id", id).put("type", "message").put("role", "assistant")
                .put("model", inboundModel).put("content", content)
                .put("stop_reason", mapStopReason(response.finishReason())).putNull("stop_sequence")
                .put("usage", encodeUsage(u));
    }

    static String mapStopReason(FinishReason reason) {
        if (reason == null) return "end_turn";
        return switch (reason) {
            case STOP -> "end_turn";
            case LENGTH -> "max_tokens";
            case TOOL_CALLS -> "tool_use";
            case CONTENT_FILTER -> "refusal";
        };
    }

    static JsonObject encodeUsage(CanonicalUsage u) {
        var json = new JsonObject().put("input_tokens", u.inputTokens()).put("output_tokens", u.outputTokensIncludingReasoning());
        if (u.cacheReadTokens() > 0) json.put("cache_read_input_tokens", u.cacheReadTokens());
        if (u.cacheWriteTokens() > 0) json.put("cache_creation_input_tokens", u.cacheWriteTokens());
        return json;
    }
}
