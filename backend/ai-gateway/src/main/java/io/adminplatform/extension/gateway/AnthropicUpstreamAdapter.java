package io.adminplatform.extension.gateway;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwCodecSupport.*;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;

final class AnthropicUpstreamAdapter implements GwUpstreamAdapter {
    static final AnthropicUpstreamAdapter INSTANCE = new AnthropicUpstreamAdapter();

    private AnthropicUpstreamAdapter() {}

    @Override public Protocol protocol() { return Protocol.ANTHROPIC; }

    @Override public boolean supports(RouteType type) { return type == RouteType.CHAT; }

    @Override
    public String upstreamPath(RouteType type, String upstreamModel, boolean stream, String inboundQuery) {
        if (type != RouteType.CHAT) {
            throw new GwProtocolException(400, "UNSUPPORTED_TARGET_PROTOCOL", "Anthropic only supports CHAT");
        }
        return "/v1/messages" + GwFastPath.forwardQuery(inboundQuery);
    }

    @Override
    public JsonObject encodeChatRequest(CanonicalChatRequest request, Target target, Route route) {
        int maxTokens = request.maxTokens() != null ? request.maxTokens()
                : (route != null && route.defaultMaxTokens() > 0 ? route.defaultMaxTokens() : 4096);
        var payload = new JsonObject().put("model", target.model())
                .put("max_tokens", maxTokens)
                .put("stream", request.stream());
        String sysText = joinTextParts(request.systemParts());
        if (!sysText.isEmpty()) payload.put("system", sysText);

        var messages = new JsonArray();
        String currentRole = null;
        JsonArray currentContent = null;
        for (Message msg : request.messages()) {
            String anthropicRole = msg.role() == Role.ASSISTANT ? "assistant" : "user";
            JsonArray blocks = encodeMessageBlocks(msg);
            if (blocks.isEmpty()) continue;
            if (anthropicRole.equals(currentRole) && currentContent != null) {
                currentContent.addAll(blocks);
            } else {
                currentRole = anthropicRole;
                currentContent = blocks;
                messages.add(new JsonObject().put("role", anthropicRole).put("content", currentContent));
            }
        }
        payload.put("messages", messages);

        if (!request.tools().isEmpty()) {
            var tools = new JsonArray();
            for (ToolDefinition td : request.tools()) {
                tools.add(new JsonObject().put("name", td.name())
                        .put("description", td.description() == null ? "" : td.description())
                        .put("input_schema", td.parametersSchema() == null ? new JsonObject() : td.parametersSchema()));
            }
            payload.put("tools", tools);
        }
        if (request.toolChoice() != null) {
            payload.put("tool_choice", switch (request.toolChoice().type()) {
                case AUTO -> new JsonObject().put("type", "auto");
                case NONE -> new JsonObject().put("type", "none");
                case REQUIRED -> new JsonObject().put("type", "any");
                case SPECIFIC -> new JsonObject().put("type", "tool").put("name", request.toolChoice().name());
            });
        }
        if (request.temperature() != null) payload.put("temperature", request.temperature());
        if (request.topP() != null) payload.put("top_p", request.topP());
        if (request.stopSequences() != null && !request.stopSequences().isEmpty()) {
            payload.put("stop_sequences", new JsonArray(request.stopSequences()));
        }
        return payload;
    }

    private static JsonArray encodeMessageBlocks(Message msg) {
        var blocks = new JsonArray();
        for (ContentPart part : msg.parts()) {
            switch (part) {
                case ThinkingPart tp -> {
                    var block = new JsonObject().put("type", "thinking").put("thinking", tp.text());
                    if (tp.signature() != null) block.put("signature", tp.signature());
                    blocks.add(block);
                }
                case TextPart tp -> {
                    if (tp.text() != null && !tp.text().isEmpty()) {
                        blocks.add(new JsonObject().put("type", "text").put("text", tp.text()));
                    }
                }
                case ImagePart img -> {
                    String data = requireBase64(img);
                    blocks.add(new JsonObject().put("type", "image").put("source",
                            new JsonObject().put("type", "base64").put("media_type", img.mimeType()).put("data", data)));
                }
                case ToolCallPart tc -> blocks.add(new JsonObject().put("type", "tool_use")
                        .put("id", tc.callId()).put("name", tc.name())
                        .put("input", parseJsonObject(tc.argumentsJson())));
                case ToolResultPart tr -> {
                    var block = new JsonObject().put("type", "tool_result")
                            .put("tool_use_id", tr.callId())
                            .put("content", tr.contentText() == null ? "" : tr.contentText());
                    if (tr.isError()) block.put("is_error", true);
                    blocks.add(block);
                }
            }
        }
        return blocks;
    }

    @Override
    public CanonicalChatResponse decodeChatResponse(JsonObject body, String upstreamModel) {
        var parts = new ArrayList<ContentPart>();
        for (Object item : body.getJsonArray("content", new JsonArray())) {
            if (!(item instanceof JsonObject block)) continue;
            switch (block.getString("type", "")) {
                case "thinking" -> parts.add(new ThinkingPart(block.getString("thinking", ""), block.getString("signature")));
                case "text" -> parts.add(new TextPart(block.getString("text", "")));
                case "tool_use" -> parts.add(new ToolCallPart(block.getString("id", ""),
                        block.getString("name", ""), block.getJsonObject("input", new JsonObject()).encode()));
                default -> {}
            }
        }
        FinishReason reason = decodeStopReason(body.getString("stop_reason"));
        JsonObject usage = body.getJsonObject("usage");
        CanonicalUsage u = GwUsageNormalizer.decode(Protocol.ANTHROPIC, usage);
        return new CanonicalChatResponse(body.getString("id"), body.getString("model", upstreamModel),
                List.copyOf(parts), reason, u);
    }

    static FinishReason decodeStopReason(String raw) {
        if (raw == null) return FinishReason.STOP;
        return switch (raw) {
            case "max_tokens" -> FinishReason.LENGTH;
            case "tool_use" -> FinishReason.TOOL_CALLS;
            case "refusal" -> FinishReason.CONTENT_FILTER;
            default -> FinishReason.STOP;
        };
    }

    @Override
    public StreamDecoder newStreamDecoder(String upstreamModel) {
        return new AnthropicStreamDecoder(upstreamModel);
    }

    private static final class AnthropicStreamDecoder implements StreamDecoder {
        private final String upstreamModel;
        private final List<CanonicalStreamEvent> pending = new ArrayList<>();
        private final Map<Integer, Integer> blockToCallIndex = new HashMap<>();
        private final SseFrameParser sse;
        private int nextCallIndex;
        private CanonicalUsage latestUsage = CanonicalUsage.ZERO;
        private FinishReason finishReason;
        private boolean ended;

        AnthropicStreamDecoder(String upstreamModel) {
            this.upstreamModel = upstreamModel;
            this.sse = new SseFrameParser(this::onFrame);
        }

        @Override
        public List<CanonicalStreamEvent> accept(Buffer chunk) {
            pending.clear();
            sse.accept(chunk);
            return List.copyOf(pending);
        }

        @Override
        public List<CanonicalStreamEvent> finish() {
            pending.clear();
            sse.finish();
            if (!ended) {
                ended = true;
                pending.add(new CanonicalStreamEvent.MessageEnd(finishReason == null ? FinishReason.STOP : finishReason));
            }
            return List.copyOf(pending);
        }

        private void onFrame(String eventName, String raw) {
            JsonObject payload;
            try {
                payload = SseFrameParser.parseJson(raw);
            } catch (RuntimeException ignored) {
                return;
            }
            String type = payload.getString("type", eventName);
            if (type == null) return;
            switch (type) {
                case "message_start" -> {
                    JsonObject msg = payload.getJsonObject("message", new JsonObject());
                    JsonObject u = msg.getJsonObject("usage");
                    CanonicalUsage initial = GwUsageNormalizer.decode(Protocol.ANTHROPIC, u);
                    if (initial != null) latestUsage = initial;
                    pending.add(new CanonicalStreamEvent.MessageStart(
                            msg.getString("id"), msg.getString("model", upstreamModel), initial));
                }
                case "content_block_start" -> {
                    int idx = payload.getInteger("index", 0);
                    JsonObject block = payload.getJsonObject("content_block", new JsonObject());
                    if ("tool_use".equals(block.getString("type"))) {
                        int callIdx = nextCallIndex++;
                        blockToCallIndex.put(idx, callIdx);
                        pending.add(new CanonicalStreamEvent.ToolCallStart(
                                callIdx, block.getString("id", "call_" + callIdx), block.getString("name", "")));
                    }
                }
                case "content_block_delta" -> {
                    int idx = payload.getInteger("index", 0);
                    JsonObject delta = payload.getJsonObject("delta", new JsonObject());
                    switch (delta.getString("type", "")) {
                        case "thinking_delta" -> {
                            String text = delta.getString("thinking");
                            if (text != null && !text.isEmpty()) pending.add(new CanonicalStreamEvent.ThinkingDelta(text));
                        }
                        case "text_delta" -> {
                            String text = delta.getString("text");
                            if (text != null && !text.isEmpty()) pending.add(new CanonicalStreamEvent.TextDelta(text));
                        }
                        case "input_json_delta" -> {
                            Integer callIdx = blockToCallIndex.get(idx);
                            String partial = delta.getString("partial_json");
                            if (callIdx != null && partial != null && !partial.isEmpty()) {
                                pending.add(new CanonicalStreamEvent.ToolCallArgsDelta(callIdx, partial));
                            }
                        }
                        default -> {}
                    }
                }
                case "content_block_stop" -> {
                    int idx = payload.getInteger("index", 0);
                    Integer callIdx = blockToCallIndex.remove(idx);
                    if (callIdx != null) pending.add(new CanonicalStreamEvent.ToolCallEnd(callIdx));
                }
                case "message_delta" -> {
                    JsonObject delta = payload.getJsonObject("delta", new JsonObject());
                    if (delta.getString("stop_reason") != null) {
                        finishReason = decodeStopReason(delta.getString("stop_reason"));
                    }
                    JsonObject u = payload.getJsonObject("usage");
                    CanonicalUsage updated = GwUsageNormalizer.decode(Protocol.ANTHROPIC, u, latestUsage);
                    if (updated != null) {
                        latestUsage = updated;
                        pending.add(new CanonicalStreamEvent.UsageUpdate(updated));
                    }
                }
                case "message_stop" -> {
                    if (!ended) {
                        ended = true;
                        pending.add(new CanonicalStreamEvent.MessageEnd(finishReason == null ? FinishReason.STOP : finishReason));
                    }
                }
                default -> {}
            }
        }
    }
}
