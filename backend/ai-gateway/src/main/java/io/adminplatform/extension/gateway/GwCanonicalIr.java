package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonObject;
import java.util.List;

final class GwCanonicalIr {
    private GwCanonicalIr() {}

    enum Role { USER, ASSISTANT, TOOL }

    sealed interface ContentPart permits TextPart, ImagePart, ThinkingPart, ToolCallPart, ToolResultPart {}

    record TextPart(String text) implements ContentPart {}

    record ImagePart(String mimeType, String base64Data, String url) implements ContentPart {}

    record ThinkingPart(String text, String signature) implements ContentPart {}

    record ToolCallPart(String callId, String name, String argumentsJson) implements ContentPart {}

    record ToolResultPart(String callId, String toolName, String contentText, boolean isError) implements ContentPart {}

    record Message(Role role, List<ContentPart> parts) {}

    record ToolDefinition(String name, String description, JsonObject parametersSchema) {}

    enum ToolChoiceType { AUTO, NONE, REQUIRED, SPECIFIC }

    record ToolChoice(ToolChoiceType type, String name) {}

    enum ResponseFormatType { TEXT, JSON_OBJECT, JSON_SCHEMA }

    record ResponseFormat(ResponseFormatType type, String schemaName, JsonObject jsonSchema) {}

    record CanonicalChatRequest(
            String modelCode,
            boolean stream,
            List<ContentPart> systemParts,
            List<Message> messages,
            List<ToolDefinition> tools,
            ToolChoice toolChoice,
            Integer maxTokens,
            Double temperature,
            Double topP,
            List<String> stopSequences,
            ResponseFormat responseFormat) {}

    enum FinishReason { STOP, LENGTH, TOOL_CALLS, CONTENT_FILTER }

    record CanonicalUsage(long inputTokens, long outputTokens, long reasoningTokens,
                          long cacheReadTokens, long cacheWriteTokens) {
        static final CanonicalUsage ZERO = new CanonicalUsage(0, 0, 0, 0, 0);

        long promptTokensIncludingCache() {
            return inputTokens + cacheReadTokens + cacheWriteTokens;
        }

        long outputTokensIncludingReasoning() {
            return outputTokens + reasoningTokens;
        }

        GwPricingCalculator.Usage toPricingUsage() {
            return new GwPricingCalculator.Usage(inputTokens, outputTokens, reasoningTokens, cacheReadTokens, cacheWriteTokens);
        }
    }

    record CanonicalChatResponse(
            String id,
            String modelCode,
            List<ContentPart> parts,
            FinishReason finishReason,
            CanonicalUsage usage) {}

    sealed interface CanonicalStreamEvent {
        record MessageStart(String id, String modelCode, CanonicalUsage initialUsage) implements CanonicalStreamEvent {}
        record ThinkingDelta(String text) implements CanonicalStreamEvent {}
        record TextDelta(String text) implements CanonicalStreamEvent {}
        record ToolCallStart(int callIndex, String callId, String name) implements CanonicalStreamEvent {}
        record ToolCallArgsDelta(int callIndex, String argsDelta) implements CanonicalStreamEvent {}
        record ToolCallEnd(int callIndex) implements CanonicalStreamEvent {}
        record UsageUpdate(CanonicalUsage usage) implements CanonicalStreamEvent {}
        record MessageEnd(FinishReason finishReason) implements CanonicalStreamEvent {}
    }

    record CanonicalEmbeddingRequest(String modelCode, List<String> inputs, Integer dimensions, String encodingFormat) {}

    record CanonicalEmbeddingResponse(String modelCode, List<List<Double>> embeddings, CanonicalUsage usage) {}

    record CanonicalImageRequest(String modelCode, String prompt, int n, String size, String quality, String responseFormat) {}

    record ImageData(String base64Json, String url, String revisedPrompt) {}

    record CanonicalImageResponse(long created, List<ImageData> images) {}

    record CanonicalMediaJobRequest(
            String modelCode,
            GwConfigSnapshot.RouteType routeType,
            String prompt,
            List<ImagePart> referenceImages,
            Integer count,
            Integer durationSec,
            String aspectRatio,
            String resolution,
            String quality,
            Boolean audio,
            JsonObject vendorOptions) {
        JsonObject toSpecJson() {
            // Strictly exclude prompt and referenceImages from persisted spec_json.
            JsonObject spec = new JsonObject().put("routeType", routeType.name());
            if (count != null) spec.put("count", count);
            if (durationSec != null) spec.put("durationSec", durationSec);
            if (aspectRatio != null) spec.put("aspectRatio", aspectRatio);
            if (resolution != null) spec.put("resolution", resolution);
            if (quality != null) spec.put("quality", quality);
            if (audio != null) spec.put("audio", audio);
            return spec;
        }

        GwPricingCalculator.MediaSpec toPricingSpec() {
            int c = count != null && count > 0 ? count : 1;
            int d = durationSec != null && durationSec > 0 ? durationSec : 1;
            return new GwPricingCalculator.MediaSpec(c, d, resolution, resolution, quality, audio);
        }
    }
}
