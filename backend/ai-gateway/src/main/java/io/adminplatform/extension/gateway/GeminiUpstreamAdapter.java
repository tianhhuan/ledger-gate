package io.adminplatform.extension.gateway;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwCodecSupport.*;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;

final class GeminiUpstreamAdapter implements GwUpstreamAdapter {
    static final GeminiUpstreamAdapter INSTANCE = new GeminiUpstreamAdapter();

    private GeminiUpstreamAdapter() {}

    @Override public Protocol protocol() { return Protocol.GEMINI; }

    @Override
    public boolean supports(RouteType type) {
        return type == RouteType.CHAT || type == RouteType.EMBEDDING || type == RouteType.IMAGE || type == RouteType.VIDEO;
    }

    @Override
    public String upstreamPath(RouteType type, String upstreamModel, boolean stream, String inboundQuery) {
        String encodedModel = URLEncoder.encode(upstreamModel, StandardCharsets.UTF_8).replace("+", "%20");
        String action = switch (type) {
            case CHAT -> stream ? "streamGenerateContent" : "generateContent";
            case EMBEDDING -> "embedContent";
            case IMAGE -> "generateContent";
            default -> throw new GwProtocolException(400, "UNSUPPORTED_OPERATION", "Unsupported route type: " + type);
        };
        String base = "/v1beta/models/" + encodedModel + ":" + action;
        String forwarded = GwFastPath.forwardQuery(inboundQuery);
        if (type == RouteType.CHAT && stream) {
            if (forwarded.isEmpty()) return base + "?alt=sse";
            if (!forwarded.contains("alt=")) return base + forwarded + "&alt=sse";
        }
        return base + forwarded;
    }

    @Override
    public JsonObject encodeChatRequest(CanonicalChatRequest request, Target target, Route route) {
        var payload = new JsonObject();
        String sysText = joinTextParts(request.systemParts());
        if (!sysText.isEmpty()) {
            payload.put("systemInstruction", new JsonObject().put("parts", new JsonArray()
                    .add(new JsonObject().put("text", sysText))));
        }
        var contents = new JsonArray();
        for (Message msg : request.messages()) {
            String role = msg.role() == Role.ASSISTANT ? "model" : "user";
            var parts = new JsonArray();
            for (ContentPart part : msg.parts()) {
                switch (part) {
                    case TextPart tp -> {
                        if (tp.text() != null && !tp.text().isEmpty()) parts.add(new JsonObject().put("text", tp.text()));
                    }
                    case ImagePart img -> {
                        String data = requireBase64(img);
                        parts.add(new JsonObject().put("inlineData",
                                new JsonObject().put("mimeType", img.mimeType()).put("data", data)));
                    }
                    case ToolCallPart tc -> parts.add(new JsonObject().put("functionCall",
                            new JsonObject().put("name", tc.name()).put("args", parseJsonObject(tc.argumentsJson()))));
                    case ToolResultPart tr -> parts.add(new JsonObject().put("functionResponse",
                            new JsonObject().put("name", tr.toolName() == null || tr.toolName().isBlank() ? "unknown" : tr.toolName())
                                    .put("response", new JsonObject().put("content", tr.contentText() == null ? "" : tr.contentText()))));
                    case ThinkingPart ignored -> {}
                }
            }
            if (!parts.isEmpty()) contents.add(new JsonObject().put("role", role).put("parts", parts));
        }
        payload.put("contents", contents);

        if (!request.tools().isEmpty()) {
            var decls = new JsonArray();
            for (ToolDefinition td : request.tools()) {
                decls.add(new JsonObject().put("name", td.name())
                        .put("description", td.description() == null ? "" : td.description())
                        .put("parameters", td.parametersSchema() == null ? new JsonObject() : td.parametersSchema()));
            }
            payload.put("tools", new JsonArray().add(new JsonObject().put("functionDeclarations", decls)));
        }
        if (request.toolChoice() != null) {
            var fcc = new JsonObject();
            switch (request.toolChoice().type()) {
                case AUTO -> fcc.put("mode", "AUTO");
                case NONE -> fcc.put("mode", "NONE");
                case REQUIRED -> fcc.put("mode", "ANY");
                case SPECIFIC -> fcc.put("mode", "ANY")
                        .put("allowedFunctionNames", new JsonArray().add(request.toolChoice().name()));
            }
            payload.put("toolConfig", new JsonObject().put("functionCallingConfig", fcc));
        }
        var genCfg = new JsonObject();
        if (request.maxTokens() != null) genCfg.put("maxOutputTokens", request.maxTokens());
        if (request.temperature() != null) genCfg.put("temperature", request.temperature());
        if (request.topP() != null) genCfg.put("topP", request.topP());
        if (request.stopSequences() != null && !request.stopSequences().isEmpty()) {
            genCfg.put("stopSequences", new JsonArray(request.stopSequences()));
        }
        if (request.responseFormat() != null && request.responseFormat().type() != ResponseFormatType.TEXT) {
            genCfg.put("responseMimeType", "application/json");
            if (request.responseFormat().type() == ResponseFormatType.JSON_SCHEMA && request.responseFormat().jsonSchema() != null) {
                genCfg.put("responseSchema", request.responseFormat().jsonSchema());
            }
        }
        if (!genCfg.isEmpty()) payload.put("generationConfig", genCfg);
        return payload;
    }

    @Override
    public CanonicalChatResponse decodeChatResponse(JsonObject body, String upstreamModel) {
        var parts = new ArrayList<ContentPart>();
        JsonArray candidates = body.getJsonArray("candidates", new JsonArray());
        JsonObject candidate = candidates.isEmpty() ? new JsonObject() : candidates.getJsonObject(0);
        JsonObject content = candidate.getJsonObject("content", new JsonObject());
        int callSeq = 0;
        boolean hasToolCall = false;
        for (Object pObj : content.getJsonArray("parts", new JsonArray())) {
            if (!(pObj instanceof JsonObject p)) continue;
            if (Boolean.TRUE.equals(p.getBoolean("thought")) && p.getString("text") != null) {
                parts.add(new ThinkingPart(p.getString("text"), null));
            } else if (p.getString("text") != null) {
                parts.add(new TextPart(p.getString("text")));
            } else if (p.containsKey("functionCall")) {
                JsonObject fc = p.getJsonObject("functionCall");
                String id = fc.getString("id");
                if (id == null || id.isBlank()) id = "call_" + (callSeq++);
                parts.add(new ToolCallPart(id, fc.getString("name", ""), fc.getJsonObject("args", new JsonObject()).encode()));
                hasToolCall = true;
            }
        }
        FinishReason reason = decodeFinishReason(candidate.getString("finishReason"), hasToolCall);
        CanonicalUsage usage = decodeUsage(body.getJsonObject("usageMetadata"));
        return new CanonicalChatResponse("gemini-" + UUID.randomUUID(), upstreamModel, List.copyOf(parts), reason, usage);
    }

    static FinishReason decodeFinishReason(String raw, boolean hasToolCall) {
        if (hasToolCall && (raw == null || "STOP".equals(raw))) return FinishReason.TOOL_CALLS;
        if (raw == null) return FinishReason.STOP;
        return switch (raw) {
            case "MAX_TOKENS" -> FinishReason.LENGTH;
            case "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII" -> FinishReason.CONTENT_FILTER;
            default -> FinishReason.STOP;
        };
    }

    static CanonicalUsage decodeUsage(JsonObject um) {
        return GwUsageNormalizer.decode(Protocol.GEMINI, um);
    }

    @Override
    public JsonObject encodeEmbeddingRequest(CanonicalEmbeddingRequest request, Target target) {
        if (request.inputs().size() > 1) {
            throw new GwProtocolException(400, "INVALID_REQUEST", "Gemini :embedContent supports a single input text");
        }
        var payload = new JsonObject().put("content", new JsonObject().put("parts",
                new JsonArray().add(new JsonObject().put("text", request.inputs().getFirst()))));
        if (request.dimensions() != null) payload.put("outputDimensionality", request.dimensions());
        return payload;
    }

    @Override
    public CanonicalEmbeddingResponse decodeEmbeddingResponse(JsonObject body, String upstreamModel) {
        JsonObject embedding = body.getJsonObject("embedding", new JsonObject());
        JsonArray arr = embedding.getJsonArray("values", new JsonArray());
        var values = new ArrayList<Double>(arr.size());
        for (Object v : arr) {
            if (v instanceof Number n) values.add(n.doubleValue());
        }
        CanonicalUsage usage = decodeUsage(body.getJsonObject("usageMetadata"));
        return new CanonicalEmbeddingResponse(upstreamModel, List.of(List.copyOf(values)), usage);
    }

    @Override
    public JsonObject encodeImageRequest(CanonicalImageRequest request, Target target) {
        var genCfg = new JsonObject().put("responseModalities", new JsonArray().add("IMAGE"))
                .put("candidateCount", request.n());
        return new JsonObject().put("contents", new JsonArray().add(new JsonObject().put("role", "user")
                .put("parts", new JsonArray().add(new JsonObject().put("text", request.prompt())))))
                .put("generationConfig", genCfg);
    }

    @Override
    public CanonicalImageResponse decodeImageResponse(JsonObject body, String upstreamModel) {
        var images = new ArrayList<ImageData>();
        for (Object cObj : body.getJsonArray("candidates", new JsonArray())) {
            if (!(cObj instanceof JsonObject candidate)) continue;
            JsonObject content = candidate.getJsonObject("content", new JsonObject());
            for (Object pObj : content.getJsonArray("parts", new JsonArray())) {
                if (!(pObj instanceof JsonObject part)) continue;
                JsonObject inline = part.getJsonObject("inlineData");
                if (inline == null) inline = part.getJsonObject("inline_data");
                if (inline != null && inline.getString("data") != null) {
                    images.add(new ImageData(inline.getString("data"), null, null));
                }
            }
        }
        return new CanonicalImageResponse(Instant.now().getEpochSecond(), List.copyOf(images));
    }

    @Override
    public StreamDecoder newStreamDecoder(String upstreamModel) {
        return new GeminiStreamDecoder(upstreamModel);
    }

    private static final class GeminiStreamDecoder implements StreamDecoder {
        private final String upstreamModel;
        private final List<CanonicalStreamEvent> pending = new ArrayList<>();
        private final SseFrameParser sse;
        private boolean started;
        private boolean hasToolCall;
        private int callSeq;
        private String rawFinishReason;
        private boolean ended;

        GeminiStreamDecoder(String upstreamModel) {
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
                pending.add(new CanonicalStreamEvent.MessageEnd(decodeFinishReason(rawFinishReason, hasToolCall)));
            }
            return List.copyOf(pending);
        }

        private void onFrame(String event, String raw) {
            JsonObject payload;
            try {
                payload = SseFrameParser.parseJson(raw);
            } catch (RuntimeException ignored) {
                return;
            }
            if (!started) {
                started = true;
                pending.add(new CanonicalStreamEvent.MessageStart("gemini-" + UUID.randomUUID(), upstreamModel, null));
            }
            JsonArray candidates = payload.getJsonArray("candidates");
            if (candidates != null && !candidates.isEmpty()) {
                JsonObject candidate = candidates.getJsonObject(0);
                JsonObject content = candidate.getJsonObject("content", new JsonObject());
                for (Object pObj : content.getJsonArray("parts", new JsonArray())) {
                    if (!(pObj instanceof JsonObject p)) continue;
                    if (Boolean.TRUE.equals(p.getBoolean("thought")) && p.getString("text") != null) {
                        pending.add(new CanonicalStreamEvent.ThinkingDelta(p.getString("text")));
                    } else if (p.getString("text") != null) {
                        pending.add(new CanonicalStreamEvent.TextDelta(p.getString("text")));
                    } else if (p.containsKey("functionCall")) {
                        JsonObject fc = p.getJsonObject("functionCall");
                        int idx = callSeq++;
                        hasToolCall = true;
                        String id = fc.getString("id");
                        if (id == null || id.isBlank()) id = "call_" + idx;
                        String name = fc.getString("name", "");
                        String args = fc.getJsonObject("args", new JsonObject()).encode();
                        pending.add(new CanonicalStreamEvent.ToolCallStart(idx, id, name));
                        pending.add(new CanonicalStreamEvent.ToolCallArgsDelta(idx, args));
                        pending.add(new CanonicalStreamEvent.ToolCallEnd(idx));
                    }
                }
                String reason = candidate.getString("finishReason");
                if (reason != null && !reason.isEmpty()) rawFinishReason = reason;
            }
            CanonicalUsage usage = decodeUsage(payload.getJsonObject("usageMetadata"));
            if (usage != null) {
                pending.add(new CanonicalStreamEvent.UsageUpdate(usage));
            }
        }
    }
}
