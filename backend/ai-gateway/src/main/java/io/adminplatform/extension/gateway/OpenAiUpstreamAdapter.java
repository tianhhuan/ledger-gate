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

final class OpenAiUpstreamAdapter implements GwUpstreamAdapter {
    static final OpenAiUpstreamAdapter INSTANCE = new OpenAiUpstreamAdapter();

    private OpenAiUpstreamAdapter() {}

    @Override public Protocol protocol() { return Protocol.OPENAI; }

    @Override
    public boolean supports(RouteType type) {
        return type == RouteType.CHAT || type == RouteType.EMBEDDING || type == RouteType.IMAGE
                || type == RouteType.VIDEO || type == RouteType.AUDIO_STT || type == RouteType.AUDIO_TTS;
    }

    @Override
    public String upstreamPath(RouteType type, String upstreamModel, boolean stream, String inboundQuery) {
        String path = switch (type) {
            case CHAT -> "/v1/chat/completions";
            case EMBEDDING -> "/v1/embeddings";
            case IMAGE -> "/v1/images/generations";
            default -> throw new GwProtocolException(400, "UNSUPPORTED_OPERATION", "Unsupported route type: " + type);
        };
        return path + GwFastPath.forwardQuery(inboundQuery);
    }

    @Override
    public JsonObject encodeChatRequest(CanonicalChatRequest request, Target target, Route route) {
        var messages = new JsonArray();
        String sysText = joinTextParts(request.systemParts());
        if (!sysText.isEmpty()) {
            messages.add(new JsonObject().put("role", "system").put("content", sysText));
        }
        for (Message msg : request.messages()) {
            switch (msg.role()) {
                case USER -> messages.add(encodeUserMessage(msg.parts()));
                case ASSISTANT -> messages.add(encodeAssistantMessage(msg.parts()));
                case TOOL -> {
                    for (ContentPart part : msg.parts()) {
                        if (part instanceof ToolResultPart tr) {
                            messages.add(new JsonObject().put("role", "tool")
                                    .put("tool_call_id", tr.callId())
                                    .put("content", tr.contentText() == null ? "" : tr.contentText()));
                        }
                    }
                }
            }
        }
        var payload = new JsonObject().put("model", target.model()).put("messages", messages).put("stream", request.stream());
        if (request.stream() && target.provider().injectStreamUsage()) {
            payload.put("stream_options", new JsonObject().put("include_usage", true));
        }
        if (!request.tools().isEmpty()) {
            var tools = new JsonArray();
            for (ToolDefinition td : request.tools()) {
                tools.add(new JsonObject().put("type", "function").put("function",
                        new JsonObject().put("name", td.name()).put("description", td.description() == null ? "" : td.description())
                                .put("parameters", td.parametersSchema() == null ? new JsonObject() : td.parametersSchema())));
            }
            payload.put("tools", tools);
        }
        if (request.toolChoice() != null) {
            payload.put("tool_choice", switch (request.toolChoice().type()) {
                case AUTO -> "auto";
                case NONE -> "none";
                case REQUIRED -> "required";
                case SPECIFIC -> new JsonObject().put("type", "function")
                        .put("function", new JsonObject().put("name", request.toolChoice().name()));
            });
        }
        if (request.maxTokens() != null) payload.put("max_tokens", request.maxTokens());
        if (request.temperature() != null) payload.put("temperature", request.temperature());
        if (request.topP() != null) payload.put("top_p", request.topP());
        if (request.stopSequences() != null && !request.stopSequences().isEmpty()) {
            payload.put("stop", new JsonArray(request.stopSequences()));
        }
        if (request.responseFormat() != null) {
            payload.put("response_format", switch (request.responseFormat().type()) {
                case TEXT -> new JsonObject().put("type", "text");
                case JSON_OBJECT -> new JsonObject().put("type", "json_object");
                case JSON_SCHEMA -> new JsonObject().put("type", "json_schema").put("json_schema",
                        new JsonObject().put("name", request.responseFormat().schemaName() == null ? "response" : request.responseFormat().schemaName())
                                .put("schema", request.responseFormat().jsonSchema() == null ? new JsonObject() : request.responseFormat().jsonSchema()));
            });
        }
        GwUpstreamParams.apply(payload, target);
        return payload;
    }

    private static JsonObject encodeUserMessage(List<ContentPart> parts) {
        if (parts.size() == 1 && parts.getFirst() instanceof TextPart tp) {
            return new JsonObject().put("role", "user").put("content", tp.text());
        }
        var content = new JsonArray();
        for (ContentPart part : parts) {
            if (part instanceof TextPart tp) {
                content.add(new JsonObject().put("type", "text").put("text", tp.text()));
            } else if (part instanceof ImagePart img) {
                String url = img.url() != null ? img.url() : "data:" + img.mimeType() + ";base64," + img.base64Data();
                content.add(new JsonObject().put("type", "image_url").put("image_url", new JsonObject().put("url", url)));
            }
        }
        return new JsonObject().put("role", "user").put("content", content);
    }

    private static JsonObject encodeAssistantMessage(List<ContentPart> parts) {
        String reasoning = joinThinkingParts(parts);
        String text = joinTextParts(parts);
        var toolCalls = new JsonArray();
        for (ContentPart part : parts) {
            if (part instanceof ToolCallPart tc) {
                toolCalls.add(new JsonObject().put("id", tc.callId()).put("type", "function")
                        .put("function", new JsonObject().put("name", tc.name())
                                .put("arguments", tc.argumentsJson() == null ? "{}" : tc.argumentsJson())));
            }
        }
        var msg = new JsonObject().put("role", "assistant");
        if (!toolCalls.isEmpty() && text.isEmpty()) msg.putNull("content");
        else msg.put("content", text);
        if (!reasoning.isEmpty()) msg.put("reasoning_content", reasoning);
        if (!toolCalls.isEmpty()) msg.put("tool_calls", toolCalls);
        return msg;
    }

    @Override
    public CanonicalChatResponse decodeChatResponse(JsonObject body, String upstreamModel) {
        JsonArray choices = body.getJsonArray("choices", new JsonArray());
        JsonObject choice = choices.isEmpty() ? new JsonObject() : choices.getJsonObject(0);
        JsonObject message = choice.getJsonObject("message", new JsonObject());
        var parts = new ArrayList<ContentPart>();
        String reasoning = message.getString("reasoning_content");
        if (reasoning != null && !reasoning.isEmpty()) parts.add(new ThinkingPart(reasoning, null));
        String content = message.getString("content");
        if (content != null && !content.isEmpty()) parts.add(new TextPart(content));
        JsonArray toolCalls = message.getJsonArray("tool_calls");
        if (toolCalls != null) {
            for (Object tcObj : toolCalls) {
                if (!(tcObj instanceof JsonObject tc)) continue;
                JsonObject fn = tc.getJsonObject("function", new JsonObject());
                parts.add(new ToolCallPart(tc.getString("id", ""), fn.getString("name", ""), fn.getString("arguments", "{}")));
            }
        }
        FinishReason reason = decodeFinishReason(choice.getString("finish_reason"));
        CanonicalUsage usage = decodeUsage(body.getJsonObject("usage"));
        return new CanonicalChatResponse(body.getString("id"), body.getString("model", upstreamModel),
                List.copyOf(parts), reason, usage);
    }

    static FinishReason decodeFinishReason(String raw) {
        if (raw == null) return FinishReason.STOP;
        return switch (raw) {
            case "length" -> FinishReason.LENGTH;
            case "tool_calls" -> FinishReason.TOOL_CALLS;
            case "content_filter" -> FinishReason.CONTENT_FILTER;
            default -> FinishReason.STOP;
        };
    }

    static CanonicalUsage decodeUsage(JsonObject usage) {
        return GwUsageNormalizer.decode(Protocol.OPENAI, usage);
    }

    @Override
    public JsonObject encodeEmbeddingRequest(CanonicalEmbeddingRequest request, Target target) {
        var payload = new JsonObject().put("model", target.model());
        if (request.inputs().size() == 1) payload.put("input", request.inputs().getFirst());
        else payload.put("input", new JsonArray(request.inputs()));
        if (request.dimensions() != null) payload.put("dimensions", request.dimensions());
        if (request.encodingFormat() != null) payload.put("encoding_format", request.encodingFormat());
        GwUpstreamParams.apply(payload, target);
        return payload;
    }

    @Override
    public CanonicalEmbeddingResponse decodeEmbeddingResponse(JsonObject body, String upstreamModel) {
        var embeddings = new ArrayList<List<Double>>();
        for (Object item : body.getJsonArray("data", new JsonArray())) {
            if (!(item instanceof JsonObject obj)) continue;
            JsonArray arr = obj.getJsonArray("embedding", new JsonArray());
            var vec = new ArrayList<Double>(arr.size());
            for (Object v : arr) {
                if (v instanceof Number n) vec.add(n.doubleValue());
            }
            embeddings.add(List.copyOf(vec));
        }
        JsonObject usage = body.getJsonObject("usage");
        CanonicalUsage u = decodeUsage(usage);
        return new CanonicalEmbeddingResponse(body.getString("model", upstreamModel), List.copyOf(embeddings), u);
    }

    @Override
    public JsonObject encodeImageRequest(CanonicalImageRequest request, Target target) {
        var payload = new JsonObject().put("model", target.model()).put("prompt", request.prompt()).put("n", request.n());
        if (request.size() != null) payload.put("size", request.size());
        if (request.quality() != null) payload.put("quality", request.quality());
        if (request.responseFormat() != null) payload.put("response_format", request.responseFormat());
        GwUpstreamParams.apply(payload, target);
        return payload;
    }

    @Override
    public CanonicalImageResponse decodeImageResponse(JsonObject body, String upstreamModel) {
        var images = new ArrayList<ImageData>();
        for (Object item : body.getJsonArray("data", new JsonArray())) {
            if (!(item instanceof JsonObject obj)) continue;
            images.add(new ImageData(obj.getString("b64_json"), obj.getString("url"), obj.getString("revised_prompt")));
        }
        return new CanonicalImageResponse(longOrZero(body, "created"), List.copyOf(images));
    }

    @Override
    public StreamDecoder newStreamDecoder(String upstreamModel) {
        return new OpenAiStreamDecoder(upstreamModel);
    }

    private static final class OpenAiStreamDecoder implements StreamDecoder {
        private final String upstreamModel;
        private final List<CanonicalStreamEvent> pending = new ArrayList<>();
        private final Map<Integer, String> openToolCalls = new HashMap<>();
        private final SseFrameParser sse;
        private boolean started;
        private boolean ended;
        private FinishReason finishReason;

        OpenAiStreamDecoder(String upstreamModel) {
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
            emitEndIfNeeded();
            return List.copyOf(pending);
        }

        private void onFrame(String event, String raw) {
            if ("[DONE]".equals(raw)) {
                emitEndIfNeeded();
                return;
            }
            JsonObject payload;
            try {
                payload = SseFrameParser.parseJson(raw);
            } catch (RuntimeException ignored) {
                return;
            }
            if (!started) {
                started = true;
                pending.add(new CanonicalStreamEvent.MessageStart(
                        payload.getString("id"), payload.getString("model", upstreamModel), null));
            }
            JsonArray choices = payload.getJsonArray("choices");
            if (choices != null && !choices.isEmpty()) {
                JsonObject choice = choices.getJsonObject(0);
                JsonObject delta = choice.getJsonObject("delta", new JsonObject());
                String reasoning = delta.getString("reasoning_content");
                if (reasoning != null && !reasoning.isEmpty()) {
                    pending.add(new CanonicalStreamEvent.ThinkingDelta(reasoning));
                }
                String content = delta.getString("content");
                if (content != null && !content.isEmpty()) {
                    pending.add(new CanonicalStreamEvent.TextDelta(content));
                }
                JsonArray toolCalls = delta.getJsonArray("tool_calls");
                if (toolCalls != null) {
                    for (Object tcObj : toolCalls) {
                        if (!(tcObj instanceof JsonObject tc)) continue;
                        int idx = tc.getInteger("index", 0);
                        JsonObject fn = tc.getJsonObject("function", new JsonObject());
                        if (!openToolCalls.containsKey(idx)) {
                            String id = tc.getString("id", "call_" + idx);
                            String name = fn.getString("name", "");
                            openToolCalls.put(idx, id);
                            pending.add(new CanonicalStreamEvent.ToolCallStart(idx, id, name));
                        }
                        String args = fn.getString("arguments");
                        if (args != null && !args.isEmpty()) {
                            pending.add(new CanonicalStreamEvent.ToolCallArgsDelta(idx, args));
                        }
                    }
                }
                String reason = choice.getString("finish_reason");
                if (reason != null && !reason.isEmpty()) {
                    finishReason = decodeFinishReason(reason);
                    for (Integer idx : openToolCalls.keySet().stream().sorted().toList()) {
                        pending.add(new CanonicalStreamEvent.ToolCallEnd(idx));
                    }
                    openToolCalls.clear();
                }
            }
            CanonicalUsage usage = decodeUsage(payload.getJsonObject("usage"));
            if (usage != null) {
                pending.add(new CanonicalStreamEvent.UsageUpdate(usage));
            }
        }

        private void emitEndIfNeeded() {
            if (ended) return;
            ended = true;
            for (Integer idx : openToolCalls.keySet().stream().sorted().toList()) {
                pending.add(new CanonicalStreamEvent.ToolCallEnd(idx));
            }
            openToolCalls.clear();
            pending.add(new CanonicalStreamEvent.MessageEnd(finishReason == null ? FinishReason.STOP : finishReason));
        }
    }
}
