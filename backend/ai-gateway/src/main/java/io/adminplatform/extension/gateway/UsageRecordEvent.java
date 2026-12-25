package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonObject;
import java.math.BigInteger;
import java.time.Instant;

public record UsageRecordEvent(String requestId, Long virtualKeyId, Long ownerUserId, Long deptId, Long routeId,
                               Long providerId, String routeType, String inboundProtocol, String upstreamProtocol,
                               boolean transcoded, String modelCode, String upstreamModel, boolean isStream,
                               int statusCode, String errorCode, long inputTokens, long outputTokens,
                               long reasoningTokens, long cacheReadTokens, long cacheWriteTokens,
                               boolean usageEstimated, BigInteger billedNanoUsd, BigInteger upstreamCostNanoUsd,
                               Long ttftMs, long latencyMs, String clientIp, Instant createdAt,
                               Long providerKeyId, String apiSurface, Integer audioDurationMs, Integer inputCharCount,
                               String projectCode, String traceId, String failureStage, Integer upstreamStatus,
                               JsonObject diagnostics) {
    public static final String ADDRESS = "gw.usage.record";

    public UsageRecordEvent(String requestId, Long virtualKeyId, Long ownerUserId, Long deptId, Long routeId,
                               Long providerId, String routeType, String inboundProtocol, String upstreamProtocol,
                               boolean transcoded, String modelCode, String upstreamModel, boolean isStream,
                               int statusCode, String errorCode, long inputTokens, long outputTokens,
                               long reasoningTokens, long cacheReadTokens, long cacheWriteTokens,
                               boolean usageEstimated, BigInteger billedNanoUsd, BigInteger upstreamCostNanoUsd,
                               Long ttftMs, long latencyMs, String clientIp, Instant createdAt,
                               Long providerKeyId, String apiSurface, Integer audioDurationMs, Integer inputCharCount,
                               String projectCode, String traceId) {
        this(requestId, virtualKeyId, ownerUserId, deptId, routeId, providerId, routeType, inboundProtocol,
                upstreamProtocol, transcoded, modelCode, upstreamModel, isStream, statusCode, errorCode,
                inputTokens, outputTokens, reasoningTokens, cacheReadTokens, cacheWriteTokens,
                usageEstimated, billedNanoUsd, upstreamCostNanoUsd, ttftMs, latencyMs, clientIp,
                createdAt, providerKeyId, apiSurface, audioDurationMs, inputCharCount, projectCode,
                traceId, null, null, null);
    }

    public UsageRecordEvent {
        projectCode = projectCode == null ? "" : projectCode;
    }

    public UsageRecordEvent(String requestId, Long virtualKeyId, Long ownerUserId, Long deptId, Long routeId,
                            Long providerId, String routeType, String inboundProtocol, String upstreamProtocol,
                            boolean transcoded, String modelCode, String upstreamModel, boolean isStream,
                            int statusCode, String errorCode, long inputTokens, long outputTokens, long reasoningTokens,
                            long cacheReadTokens, long cacheWriteTokens, boolean usageEstimated, BigInteger billedNanoUsd,
                            BigInteger upstreamCostNanoUsd, Long ttftMs, long latencyMs, String clientIp, Instant createdAt) {
        this(requestId, virtualKeyId, ownerUserId, deptId, routeId, providerId, routeType, inboundProtocol,
                upstreamProtocol, transcoded, modelCode, upstreamModel, isStream, statusCode, errorCode, inputTokens,
                outputTokens, reasoningTokens, cacheReadTokens, cacheWriteTokens, usageEstimated, billedNanoUsd,
                upstreamCostNanoUsd, ttftMs, latencyMs, clientIp, createdAt, null, "DEFAULT", null, null, "", null);
    }

    public UsageRecordEvent(String requestId, Long virtualKeyId, Long ownerUserId, Long deptId, Long routeId,
                            Long providerId, String routeType, String inboundProtocol, String upstreamProtocol,
                            boolean transcoded, String modelCode, String upstreamModel, boolean isStream,
                            int statusCode, String errorCode, long inputTokens, long outputTokens, long reasoningTokens,
                            long cacheReadTokens, long cacheWriteTokens, boolean usageEstimated, BigInteger billedNanoUsd,
                            BigInteger upstreamCostNanoUsd, Long ttftMs, long latencyMs, String clientIp, Instant createdAt,
                            Long providerKeyId, String apiSurface) {
        this(requestId, virtualKeyId, ownerUserId, deptId, routeId, providerId, routeType, inboundProtocol,
                upstreamProtocol, transcoded, modelCode, upstreamModel, isStream, statusCode, errorCode, inputTokens,
                outputTokens, reasoningTokens, cacheReadTokens, cacheWriteTokens, usageEstimated, billedNanoUsd,
                upstreamCostNanoUsd, ttftMs, latencyMs, clientIp, createdAt, providerKeyId, apiSurface, null, null, "", null);
    }

    public UsageRecordEvent(String requestId, Long virtualKeyId, Long ownerUserId, Long deptId, Long routeId,
                            Long providerId, String routeType, String inboundProtocol, String upstreamProtocol,
                            boolean transcoded, String modelCode, String upstreamModel, boolean isStream,
                            int statusCode, String errorCode, long inputTokens, long outputTokens, long reasoningTokens,
                            long cacheReadTokens, long cacheWriteTokens, boolean usageEstimated, BigInteger billedNanoUsd,
                            BigInteger upstreamCostNanoUsd, Long ttftMs, long latencyMs, String clientIp, Instant createdAt,
                            Long providerKeyId, String apiSurface, Integer audioDurationMs, Integer inputCharCount) {
        this(requestId, virtualKeyId, ownerUserId, deptId, routeId, providerId, routeType, inboundProtocol,
                upstreamProtocol, transcoded, modelCode, upstreamModel, isStream, statusCode, errorCode, inputTokens,
                outputTokens, reasoningTokens, cacheReadTokens, cacheWriteTokens, usageEstimated, billedNanoUsd,
                upstreamCostNanoUsd, ttftMs, latencyMs, clientIp, createdAt, providerKeyId, apiSurface,
                audioDurationMs, inputCharCount, "", null);
    }

    public JsonObject json() {
        return new JsonObject().put("requestId", requestId).put("virtualKeyId", virtualKeyId)
                .put("ownerUserId", ownerUserId).put("deptId", deptId).put("routeId", routeId).put("providerId", providerId)
                .put("providerKeyId", providerKeyId).put("apiSurface", apiSurface)
                .put("audioDurationMs", audioDurationMs).put("inputCharCount", inputCharCount)
                .put("diagnostics", diagnostics)
                .put("failureStage", failureStage).put("upstreamStatus", upstreamStatus)
                .put("projectCode", projectCode).put("traceId", traceId)
                .put("routeType", routeType).put("inboundProtocol", inboundProtocol).put("upstreamProtocol", upstreamProtocol)
                .put("transcoded", transcoded).put("modelCode", modelCode).put("upstreamModel", upstreamModel)
                .put("isStream", isStream).put("statusCode", statusCode).put("errorCode", errorCode)
                .put("inputTokens", inputTokens).put("outputTokens", outputTokens).put("reasoningTokens", reasoningTokens)
                .put("cacheReadTokens", cacheReadTokens).put("cacheWriteTokens", cacheWriteTokens)
                .put("usageEstimated", usageEstimated).put("billedNanoUsd", billedNanoUsd.toString())
                .put("upstreamCostNanoUsd", upstreamCostNanoUsd.toString()).put("ttftMs", ttftMs)
                .put("latencyMs", latencyMs).put("clientIp", clientIp).put("createdAt", createdAt.toString());
    }

    public static UsageRecordEvent fromJson(JsonObject json) {
        return new UsageRecordEvent(
                json.getString("requestId"),
                json.getLong("virtualKeyId"),
                json.getLong("ownerUserId"),
                json.getLong("deptId"),
                json.getLong("routeId"),
                json.getLong("providerId"),
                json.getString("routeType"),
                json.getString("inboundProtocol"),
                json.getString("upstreamProtocol"),
                json.getBoolean("transcoded", false),
                json.getString("modelCode"),
                json.getString("upstreamModel"),
                json.getBoolean("isStream", false),
                json.getInteger("statusCode", 0),
                json.getString("errorCode"),
                json.getLong("inputTokens", 0L),
                json.getLong("outputTokens", 0L),
                json.getLong("reasoningTokens", 0L),
                json.getLong("cacheReadTokens", 0L),
                json.getLong("cacheWriteTokens", 0L),
                json.getBoolean("usageEstimated", false),
                new BigInteger(json.getString("billedNanoUsd", "0")),
                new BigInteger(json.getString("upstreamCostNanoUsd", "0")),
                json.getLong("ttftMs"),
                json.getLong("latencyMs", 0L),
                json.getString("clientIp"),
                Instant.parse(json.getString("createdAt")),
                json.getLong("providerKeyId"), json.getString("apiSurface", "DEFAULT"),
                json.getInteger("audioDurationMs"), json.getInteger("inputCharCount"),
                json.getString("projectCode", ""), json.getString("traceId"),
                json.getString("failureStage"), json.getInteger("upstreamStatus"), json.getJsonObject("diagnostics"));
    }
}
