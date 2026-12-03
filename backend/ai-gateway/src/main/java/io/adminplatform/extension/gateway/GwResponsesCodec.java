package io.adminplatform.extension.gateway;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwCanonicalIr.CanonicalStreamEvent.*;
import static io.adminplatform.extension.gateway.GwCodecSupport.*;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol;

final class GwResponsesCodec implements GwInboundCodec {
    static final GwResponsesCodec INSTANCE = new GwResponsesCodec();

    private GwResponsesCodec() {}

    @Override public Protocol protocol() { return Protocol.OPENAI; }

    @Override
    public CanonicalChatRequest decodeChat(JsonObject body, String modelCode, boolean stream) {
        return decodeResponses(body, modelCode, stream);
    }

    CanonicalChatRequest decodeResponses(JsonObject body, String modelCode, boolean stream) {
        Object prevId = body.getValue("previous_response_id");
        if (prevId != null && !(prevId instanceof String s && s.isBlank())) {
            throw new GwProtocolException(400, "unsupported_parameter",
                    "Stateful previous_response_id is not supported on non-native Responses or cross-protocol targets");
        }
        var systemParts = new ArrayList<ContentPart>();
        Object instructions = body.getValue("instructions");
        if (instructions instanceof String inst) {
            if (!inst.isEmpty()) systemParts.add(new TextPart(inst));
        } else if (instructions != null) {
            throw new GwProtocolException(400, "INVALID_REQUEST", "instructions must be a string");
        }

        Object input = body.getValue("input");
        if (input == null) {
            throw new GwProtocolException(400, "INVALID_REQUEST", "input is required");
        }
        var messages = new ArrayList<Message>();
        var toolNames = new HashMap<String, String>();
        if (input instanceof String text) {
            messages.add(new Message(Role.USER, List.of(new TextPart(text))));
        } else if (input instanceof JsonArray items) {
            for (Object rawItem : items) {
                if (!(rawItem instanceof JsonObject item)) {
                    throw new GwProtocolException(400, "INVALID_REQUEST", "Each input item must be an object");
                }
                decodeInputItem(item, systemParts, messages, toolNames);
            }
            if (messages.isEmpty() && systemParts.isEmpty()) {
                throw new GwProtocolException(400, "INVALID_REQUEST", "input must not be empty");
            }
        } else {
            throw new GwProtocolException(400, "INVALID_REQUEST", "input must be a string or an array");
        }

        var tools = new ArrayList<ToolDefinition>();
        JsonArray rawTools = body.getJsonArray("tools");
        if (rawTools != null) {
            for (Object tObj : rawTools) {
                if (!(tObj instanceof JsonObject t)) continue;
                String type = t.getString("type", "function");
                if (!"function".equals(type)) {
                    throw new GwProtocolException(400, "unsupported_parameter",
                            "Unsupported tool type for cross-protocol translation: " + type);
                }
                JsonObject fn = t.getValue("function") instanceof JsonObject nested ? nested : t;
                tools.add(new ToolDefinition(fn.getString("name", ""), fn.getString("description", ""),
                        fn.getJsonObject("parameters", new JsonObject())));
            }
        }

        ToolChoice toolChoice = decodeToolChoice(body.getValue("tool_choice"));
        Integer maxTokens = intOrNull(body, "max_output_tokens");
        if (maxTokens == null) maxTokens = intOrNull(body, "max_tokens");
        ResponseFormat responseFormat = decodeResponseFormat(body.getJsonObject("text"));
        return new CanonicalChatRequest(modelCode, stream, List.copyOf(systemParts), List.copyOf(messages),
                List.copyOf(tools), toolChoice, maxTokens, doubleOrNull(body, "temperature"),
                doubleOrNull(body, "top_p"), List.of(), responseFormat);
    }

    private static void decodeInputItem(JsonObject item, List<ContentPart> systemParts,
                                        List<Message> messages, Map<String, String> toolNames) {
        String type = item.getString("type");
        if ("function_call".equals(type)) {
            String callId = item.getString("call_id", item.getString("id", ""));
            String name = item.getString("name", "");
            if (!callId.isEmpty() && !name.isEmpty()) toolNames.put(callId, name);
            Object rawArgs = item.getValue("arguments");
            String args = rawArgs instanceof String s ? s : rawArgs instanceof JsonObject obj ? obj.encode() : "{}";
            appendAssistantPart(messages, new ToolCallPart(callId, name, args));
            return;
        }
        if ("function_call_output".equals(type)) {
            String callId = item.getString("call_id", "");
            String name = toolNames.getOrDefault(callId, item.getString("name", ""));
            if (name.isBlank()) name = "unknown";
            String output = extractResponsesText(item.getValue("output"));
            messages.add(new Message(Role.TOOL, List.of(new ToolResultPart(callId, name, output, false))));
            return;
        }
        if ("reasoning".equals(type)) {
            String summary = extractReasoningSummary(item);
            if (!summary.isEmpty()) appendAssistantPart(messages, new ThinkingPart(summary, null));
            return;
        }
        String role = item.getString("role", "");
        if (role.isEmpty()) {
            throw new GwProtocolException(400, "INVALID_REQUEST", "Input item must specify role or supported type");
        }
        switch (role) {
            case "system", "developer" -> {
                String text = extractResponsesText(item.getValue("content"));
                if (!text.isEmpty()) systemParts.add(new TextPart(text));
            }
            case "user" -> messages.add(new Message(Role.USER, decodeUserContent(item.getValue("content"))));
            case "assistant" -> {
                List<ContentPart> parts = decodeAssistantContent(item.getValue("content"));
                for (ContentPart part : parts) {
                    appendAssistantPart(messages, part);
                }
                if (parts.isEmpty()) appendAssistantPart(messages, new TextPart(""));
            }
            default -> throw new GwProtocolException(400, "INVALID_REQUEST", "Unsupported input role: " + role);
        }
    }

    private static void appendAssistantPart(List<Message> messages, ContentPart part) {
        if (!messages.isEmpty() && messages.getLast().role() == Role.ASSISTANT) {
            var combined = new ArrayList<>(messages.getLast().parts());
            combined.add(part);
            messages.set(messages.size() - 1, new Message(Role.ASSISTANT, List.copyOf(combined)));
        } else {
            messages.add(new Message(Role.ASSISTANT, List.of(part)));
        }
    }

    private static List<ContentPart> decodeUserContent(Object content) {
        if (content instanceof String text) return List.of(new TextPart(text));
        if (content instanceof JsonArray array) {
            var parts = new ArrayList<ContentPart>(array.size());
            for (Object item : array) {
                if (!(item instanceof JsonObject obj)) continue;
                String type = obj.getString("type", "input_text");
                switch (type) {
                    case "input_text", "text", "output_text" -> {
                        String text = obj.getString("text");
                        if (text != null) parts.add(new TextPart(text));
                    }
                    case "input_image", "image_url" -> {
                        Object imgVal = obj.getValue("image_url");
                        String url = imgVal instanceof JsonObject imgObj ? imgObj.getString("url")
                                : imgVal instanceof String s ? s : obj.getString("url");
                        parts.add(parseImageUrl(url));
                    }
                    default -> throw new GwProtocolException(400, "INVALID_REQUEST",
                            "Unsupported user content part type: " + type);
                }
            }
            return List.copyOf(parts);
        }
        return List.of(new TextPart(extractResponsesText(content)));
    }

    private static List<ContentPart> decodeAssistantContent(Object content) {
        if (content instanceof String text) return text.isEmpty() ? List.of() : List.of(new TextPart(text));
        if (content instanceof JsonArray array) {
            var parts = new ArrayList<ContentPart>(array.size());
            for (Object item : array) {
                if (!(item instanceof JsonObject obj)) continue;
                String type = obj.getString("type", "output_text");
                if ("output_text".equals(type) || "input_text".equals(type) || "text".equals(type)) {
                    String text = obj.getString("text");
                    if (text != null && !text.isEmpty()) parts.add(new TextPart(text));
                }
            }
            return List.copyOf(parts);
        }
        String text = extractResponsesText(content);
        return text.isEmpty() ? List.of() : List.of(new TextPart(text));
    }

    private static String extractResponsesText(Object content) {
        if (content instanceof String text) return text;
        if (content instanceof JsonArray array) {
            var sb = new StringBuilder();
            for (Object item : array) {
                if (item instanceof JsonObject obj) {
                    String type = obj.getString("type", "input_text");
                    if ("input_text".equals(type) || "output_text".equals(type) || "text".equals(type)) {
                        String text = obj.getString("text");
                        if (text != null) sb.append(text);
                    }
                } else if (item instanceof String text) {
                    sb.append(text);
                }
            }
            return sb.toString();
        }
        if (content instanceof JsonObject obj) return obj.encode();
        return content == null ? "" : content.toString();
    }

    private static String extractReasoningSummary(JsonObject item) {
        Object summary = item.getValue("summary");
        if (summary instanceof String s) return s;
        if (summary instanceof JsonArray arr) {
            var sb = new StringBuilder();
            for (Object el : arr) {
                if (el instanceof JsonObject obj && obj.getValue("text") instanceof String t) sb.append(t);
            }
            return sb.toString();
        }
        return "";
    }

    private static ToolChoice decodeToolChoice(Object raw) {
        if (raw instanceof String s) {
            return switch (s) {
                case "none" -> new ToolChoice(ToolChoiceType.NONE, null);
                case "required" -> new ToolChoice(ToolChoiceType.REQUIRED, null);
                default -> new ToolChoice(ToolChoiceType.AUTO, null);
            };
        }
        if (raw instanceof JsonObject obj && "function".equals(obj.getString("type"))) {
            String name = obj.getString("name");
            if ((name == null || name.isEmpty()) && obj.getValue("function") instanceof JsonObject nested) {
                name = nested.getString("name");
            }
            if (name != null && !name.isEmpty()) return new ToolChoice(ToolChoiceType.SPECIFIC, name);
        }
        return null;
    }

    private static ResponseFormat decodeResponseFormat(JsonObject textObj) {
        if (textObj == null) return null;
        JsonObject format = textObj.getJsonObject("format");
        if (format == null) return null;
        String type = format.getString("type", "text");
        return switch (type) {
            case "json_object" -> new ResponseFormat(ResponseFormatType.JSON_OBJECT, null, null);
            case "json_schema" -> {
                JsonObject nested = format.getJsonObject("json_schema");
                String name = format.getString("name", nested == null ? null : nested.getString("name"));
                JsonObject schema = format.getJsonObject("schema", nested == null ? null : nested.getJsonObject("schema"));
                yield new ResponseFormat(ResponseFormatType.JSON_SCHEMA, name, schema);
            }
            default -> new ResponseFormat(ResponseFormatType.TEXT, null, null);
        };
    }

    @Override
    public JsonObject encodeChatResponse(CanonicalChatResponse response, String inboundModel) {
        return encodeResponsesResponse(response, inboundModel);
    }

    JsonObject encodeResponsesResponse(CanonicalChatResponse response, String inboundModel) {
        String id = normalizeResponseId(response.id());
        String reasoning = joinThinkingParts(response.parts());
        String text = joinTextParts(response.parts());
        var output = new JsonArray();
        if (!reasoning.isEmpty()) {
            output.add(new JsonObject()
                    .put("id", "rs_" + randomToken())
                    .put("type", "reasoning")
                    .put("status", "completed")
                    .put("summary", new JsonArray().add(new JsonObject()
                            .put("type", "summary_text")
                            .put("text", reasoning))));
        }
        var toolCalls = new ArrayList<ToolCallPart>();
        for (ContentPart part : response.parts()) {
            if (part instanceof ToolCallPart tc) toolCalls.add(tc);
        }
        if (!text.isEmpty() || toolCalls.isEmpty()) {
            output.add(new JsonObject()
                    .put("id", "msg_" + randomToken())
                    .put("type", "message")
                    .put("status", "completed")
                    .put("role", "assistant")
                    .put("content", new JsonArray().add(new JsonObject()
                            .put("type", "output_text")
                            .put("text", text)
                            .put("annotations", new JsonArray()))));
        }
        for (ToolCallPart tc : toolCalls) {
            output.add(new JsonObject()
                    .put("id", "fc_" + randomToken())
                    .put("type", "function_call")
                    .put("status", "completed")
                    .put("call_id", tc.callId())
                    .put("name", tc.name())
                    .put("arguments", tc.argumentsJson() == null ? "{}" : tc.argumentsJson()));
        }
        String status = isIncomplete(response.finishReason()) ? "incomplete" : "completed";
        var result = new JsonObject()
                .put("id", id)
                .put("object", "response")
                .put("created_at", Instant.now().getEpochSecond())
                .put("status", status)
                .put("model", inboundModel)
                .put("output", output);
        if (isIncomplete(response.finishReason())) {
            result.put("incomplete_details", new JsonObject().put("reason",
                    response.finishReason() == FinishReason.LENGTH ? "max_output_tokens" : "content_filter"));
        }
        if (response.usage() != null) {
            result.put("usage", encodeUsage(response.usage()));
        }
        return result;
    }

    static JsonObject encodeUsage(CanonicalUsage u) {
        long inputTokens = u.promptTokensIncludingCache();
        long outputTokens = u.outputTokensIncludingReasoning();
        return new JsonObject()
                .put("input_tokens", inputTokens)
                .put("output_tokens", outputTokens)
                .put("total_tokens", inputTokens + outputTokens)
                .put("input_tokens_details", new JsonObject().put("cached_tokens", u.cacheReadTokens()))
                .put("output_tokens_details", new JsonObject().put("reasoning_tokens", u.reasoningTokens()));
    }

    private static boolean isIncomplete(FinishReason reason) {
        return reason == FinishReason.LENGTH || reason == FinishReason.CONTENT_FILTER;
    }

    private static String normalizeResponseId(String raw) {
        if (raw != null && raw.startsWith("resp_") && raw.length() > 5) return raw;
        return "resp_" + randomToken();
    }

    private static String randomToken() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    static final class ResponsesStreamEncoder implements GwStreamEncoder {
        private static final class ToolItem {
            final int outputIndex;
            final String itemId;
            final String callId;
            final String name;
            final StringBuilder args = new StringBuilder();

            ToolItem(int outputIndex, String itemId, String callId, String name) {
                this.outputIndex = outputIndex;
                this.itemId = itemId;
                this.callId = callId;
                this.name = name;
            }
        }

        private final String responseId = "resp_" + randomToken();
        private final long createdAt = Instant.now().getEpochSecond();
        private final String model;
        private boolean started;
        private int sequenceNumber;
        private int nextOutputIndex;

        private boolean reasoningOpen;
        private int reasoningOutputIndex;
        private String reasoningItemId;
        private final StringBuilder reasoningBuffer = new StringBuilder();

        private boolean messageOpen;
        private int messageOutputIndex;
        private String messageItemId;
        private final StringBuilder messageBuffer = new StringBuilder();

        private final Map<Integer, ToolItem> openTools = new LinkedHashMap<>();
        private final List<JsonObject> completedItems = new ArrayList<>();
        private CanonicalUsage latestUsage = CanonicalUsage.ZERO;

        ResponsesStreamEncoder(String model) {
            this.model = model;
        }

        @Override public String contentType() { return "text/event-stream; charset=utf-8"; }

        @Override
        public Buffer encode(CanonicalStreamEvent event) {
            Buffer out = Buffer.buffer();
            switch (event) {
                case MessageStart ms -> {
                    if (ms.initialUsage() != null) latestUsage = ms.initialUsage();
                    ensureStarted(out);
                }
                case ThinkingDelta td -> {
                    ensureStarted(out);
                    ensureReasoningOpen(out);
                    reasoningBuffer.append(td.text());
                    appendEvent(out, "response.reasoning_summary_text.delta", new JsonObject()
                            .put("type", "response.reasoning_summary_text.delta")
                            .put("sequence_number", sequenceNumber++)
                            .put("item_id", reasoningItemId)
                            .put("output_index", reasoningOutputIndex)
                            .put("summary_index", 0)
                            .put("delta", td.text()));
                }
                case TextDelta td -> {
                    ensureStarted(out);
                    closeReasoning(out);
                    ensureMessageOpen(out);
                    messageBuffer.append(td.text());
                    appendEvent(out, "response.output_text.delta", new JsonObject()
                            .put("type", "response.output_text.delta")
                            .put("sequence_number", sequenceNumber++)
                            .put("item_id", messageItemId)
                            .put("output_index", messageOutputIndex)
                            .put("content_index", 0)
                            .put("delta", td.text()));
                }
                case ToolCallStart tcs -> {
                    ensureStarted(out);
                    closeReasoning(out);
                    closeMessage(out);
                    int idx = nextOutputIndex++;
                    String itemId = "fc_" + randomToken();
                    var tool = new ToolItem(idx, itemId, tcs.callId(), tcs.name());
                    openTools.put(tcs.callIndex(), tool);
                    appendEvent(out, "response.output_item.added", new JsonObject()
                            .put("type", "response.output_item.added")
                            .put("sequence_number", sequenceNumber++)
                            .put("output_index", idx)
                            .put("item", new JsonObject()
                                    .put("id", itemId)
                                    .put("type", "function_call")
                                    .put("status", "in_progress")
                                    .put("call_id", tcs.callId())
                                    .put("name", tcs.name())
                                    .put("arguments", "")));
                }
                case ToolCallArgsDelta tcad -> {
                    ToolItem tool = openTools.get(tcad.callIndex());
                    if (tool != null) {
                        tool.args.append(tcad.argsDelta());
                        appendEvent(out, "response.function_call_arguments.delta", new JsonObject()
                                .put("type", "response.function_call_arguments.delta")
                                .put("sequence_number", sequenceNumber++)
                                .put("item_id", tool.itemId)
                                .put("output_index", tool.outputIndex)
                                .put("call_id", tool.callId)
                                .put("delta", tcad.argsDelta()));
                    }
                }
                case ToolCallEnd tce -> {
                    ToolItem tool = openTools.remove(tce.callIndex());
                    if (tool != null) closeTool(out, tool);
                }
                case UsageUpdate uu -> latestUsage = uu.usage();
                case MessageEnd me -> {
                    ensureStarted(out);
                    closeReasoning(out);
                    closeMessage(out);
                    for (Integer idx : openTools.keySet().stream().sorted().toList()) {
                        ToolItem tool = openTools.remove(idx);
                        if (tool != null) closeTool(out, tool);
                    }
                    String status = isIncomplete(me.finishReason()) ? "incomplete" : "completed";
                    var resp = new JsonObject()
                            .put("id", responseId)
                            .put("object", "response")
                            .put("created_at", createdAt)
                            .put("status", status)
                            .put("model", model)
                            .put("output", new JsonArray(completedItems))
                            .put("usage", encodeUsage(latestUsage));
                    if (isIncomplete(me.finishReason())) {
                        resp.put("incomplete_details", new JsonObject().put("reason",
                                me.finishReason() == FinishReason.LENGTH ? "max_output_tokens" : "content_filter"));
                    }
                    appendEvent(out, "response.completed", new JsonObject()
                            .put("type", "response.completed")
                            .put("sequence_number", sequenceNumber++)
                            .put("response", resp));
                    completedItems.clear();
                    reasoningBuffer.setLength(0);
                    messageBuffer.setLength(0);
                }
            }
            return out;
        }

        private void ensureStarted(Buffer out) {
            if (started) return;
            started = true;
            var initial = new JsonObject()
                    .put("id", responseId)
                    .put("object", "response")
                    .put("created_at", createdAt)
                    .put("status", "in_progress")
                    .put("model", model)
                    .put("output", new JsonArray());
            appendEvent(out, "response.created", new JsonObject()
                    .put("type", "response.created")
                    .put("sequence_number", sequenceNumber++)
                    .put("response", initial));
            appendEvent(out, "response.in_progress", new JsonObject()
                    .put("type", "response.in_progress")
                    .put("sequence_number", sequenceNumber++)
                    .put("response", initial));
        }

        private void ensureReasoningOpen(Buffer out) {
            if (reasoningOpen) return;
            reasoningOpen = true;
            reasoningOutputIndex = nextOutputIndex++;
            reasoningItemId = "rs_" + randomToken();
            reasoningBuffer.setLength(0);
            appendEvent(out, "response.output_item.added", new JsonObject()
                    .put("type", "response.output_item.added")
                    .put("sequence_number", sequenceNumber++)
                    .put("output_index", reasoningOutputIndex)
                    .put("item", new JsonObject()
                            .put("id", reasoningItemId)
                            .put("type", "reasoning")
                            .put("status", "in_progress")
                            .put("summary", new JsonArray())));
        }

        private void closeReasoning(Buffer out) {
            if (!reasoningOpen) return;
            reasoningOpen = false;
            String text = reasoningBuffer.toString();
            reasoningBuffer.setLength(0);
            appendEvent(out, "response.reasoning_summary_text.done", new JsonObject()
                    .put("type", "response.reasoning_summary_text.done")
                    .put("sequence_number", sequenceNumber++)
                    .put("item_id", reasoningItemId)
                    .put("output_index", reasoningOutputIndex)
                    .put("summary_index", 0)
                    .put("text", text));
            var item = new JsonObject()
                    .put("id", reasoningItemId)
                    .put("type", "reasoning")
                    .put("status", "completed")
                    .put("summary", new JsonArray().add(new JsonObject()
                            .put("type", "summary_text")
                            .put("text", text)));
            completedItems.add(item);
            appendEvent(out, "response.output_item.done", new JsonObject()
                    .put("type", "response.output_item.done")
                    .put("sequence_number", sequenceNumber++)
                    .put("output_index", reasoningOutputIndex)
                    .put("item", item));
        }

        private void ensureMessageOpen(Buffer out) {
            if (messageOpen) return;
            messageOpen = true;
            messageOutputIndex = nextOutputIndex++;
            messageItemId = "msg_" + randomToken();
            messageBuffer.setLength(0);
            appendEvent(out, "response.output_item.added", new JsonObject()
                    .put("type", "response.output_item.added")
                    .put("sequence_number", sequenceNumber++)
                    .put("output_index", messageOutputIndex)
                    .put("item", new JsonObject()
                            .put("id", messageItemId)
                            .put("type", "message")
                            .put("status", "in_progress")
                            .put("role", "assistant")
                            .put("content", new JsonArray())));
            appendEvent(out, "response.content_part.added", new JsonObject()
                    .put("type", "response.content_part.added")
                    .put("sequence_number", sequenceNumber++)
                    .put("item_id", messageItemId)
                    .put("output_index", messageOutputIndex)
                    .put("content_index", 0)
                    .put("part", new JsonObject()
                            .put("type", "output_text")
                            .put("text", "")
                            .put("annotations", new JsonArray())));
        }

        private void closeMessage(Buffer out) {
            if (!messageOpen) return;
            messageOpen = false;
            String text = messageBuffer.toString();
            messageBuffer.setLength(0);
            appendEvent(out, "response.output_text.done", new JsonObject()
                    .put("type", "response.output_text.done")
                    .put("sequence_number", sequenceNumber++)
                    .put("item_id", messageItemId)
                    .put("output_index", messageOutputIndex)
                    .put("content_index", 0)
                    .put("text", text));
            var part = new JsonObject()
                    .put("type", "output_text")
                    .put("text", text)
                    .put("annotations", new JsonArray());
            appendEvent(out, "response.content_part.done", new JsonObject()
                    .put("type", "response.content_part.done")
                    .put("sequence_number", sequenceNumber++)
                    .put("item_id", messageItemId)
                    .put("output_index", messageOutputIndex)
                    .put("content_index", 0)
                    .put("part", part));
            var item = new JsonObject()
                    .put("id", messageItemId)
                    .put("type", "message")
                    .put("status", "completed")
                    .put("role", "assistant")
                    .put("content", new JsonArray().add(part));
            completedItems.add(item);
            appendEvent(out, "response.output_item.done", new JsonObject()
                    .put("type", "response.output_item.done")
                    .put("sequence_number", sequenceNumber++)
                    .put("output_index", messageOutputIndex)
                    .put("item", item));
        }

        private void closeTool(Buffer out, ToolItem tool) {
            String args = tool.args.toString();
            tool.args.setLength(0);
            appendEvent(out, "response.function_call_arguments.done", new JsonObject()
                    .put("type", "response.function_call_arguments.done")
                    .put("sequence_number", sequenceNumber++)
                    .put("item_id", tool.itemId)
                    .put("output_index", tool.outputIndex)
                    .put("arguments", args));
            var item = new JsonObject()
                    .put("id", tool.itemId)
                    .put("type", "function_call")
                    .put("status", "completed")
                    .put("call_id", tool.callId)
                    .put("name", tool.name)
                    .put("arguments", args);
            completedItems.add(item);
            appendEvent(out, "response.output_item.done", new JsonObject()
                    .put("type", "response.output_item.done")
                    .put("sequence_number", sequenceNumber++)
                    .put("output_index", tool.outputIndex)
                    .put("item", item));
        }

        private static void appendEvent(Buffer out, String name, JsonObject data) {
            out.appendString("event: ").appendString(name).appendString("\n")
                    .appendString("data: ").appendBuffer(data.toBuffer()).appendString("\n\n");
        }
    }
}
