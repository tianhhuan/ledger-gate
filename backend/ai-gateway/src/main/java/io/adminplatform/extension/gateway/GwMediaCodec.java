package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwCodecSupport.*;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.RouteType;

/**
 * Bidirectional protocol codec for async media jobs (OpenAI Videos & Gemini Long-Running).
 */
final class GwMediaCodec {
    private GwMediaCodec() {}

    record UpstreamPollResult(
            String status,
            int progressPct,
            int outputCount,
            int outputDurationSec,
            String upstreamContentUrl,
            String inlineBase64,
            String inlineMime,
            String failureCategory,
            String errorMessage) {}

    static CanonicalMediaJobRequest decodeInbound(Protocol protocol, RouteType routeType,
                                                  String modelCode, JsonObject body) {
        return switch (protocol) {
            case OPENAI -> decodeOpenAi(routeType, modelCode, body);
            case GEMINI -> decodeGemini(routeType, modelCode, body);
            default -> throw new GwProtocolException(400, "UNSUPPORTED_PROTOCOL",
                    "Protocol " + protocol + " does not support async media jobs");
        };
    }

    static CanonicalMediaJobRequest decodeOpenAi(RouteType routeType, String modelCode, JsonObject body) {
        String prompt = body.getString("prompt");
        if (prompt == null || prompt.isBlank()) {
            throw new GwProtocolException(400, "INVALID_REQUEST", "prompt is required");
        }
        var refs = new ArrayList<ImagePart>();
        extractImagePart(body.getValue("input_reference"), refs);
        extractImagePart(body.getValue("image"), refs);
        if (body.getValue("images") instanceof JsonArray arr) {
            for (Object item : arr) extractImagePart(item, refs);
        }
        Integer count = intOrNull(body, "n");
        if (count == null && routeType == RouteType.IMAGE) count = 1;
        Integer durationSec = parseFlexibleInt(body.getValue("seconds"));
        if (durationSec == null) durationSec = parseFlexibleInt(body.getValue("duration"));
        if (durationSec == null) durationSec = parseFlexibleInt(body.getValue("duration_sec"));
        if (durationSec == null && routeType == RouteType.VIDEO) durationSec = 5;
        String resolution = body.getString("resolution");
        if (resolution == null || resolution.isBlank()) resolution = body.getString("size");
        String aspectRatio = body.getString("aspect_ratio");
        String quality = body.getString("quality");
        Boolean audio = body.getValue("audio") instanceof Boolean b ? b : null;
        JsonObject vendorOptions = body.getValue("vendor_options") instanceof JsonObject vo ? vo : null;
        return new CanonicalMediaJobRequest(modelCode, routeType, prompt, List.copyOf(refs),
                count, durationSec, aspectRatio, resolution, quality, audio, vendorOptions);
    }

    static CanonicalMediaJobRequest decodeGemini(RouteType routeType, String modelCode, JsonObject body) {
        JsonArray instances = body.getJsonArray("instances");
        if (instances == null || instances.isEmpty() || !(instances.getValue(0) instanceof JsonObject first)) {
            throw new GwProtocolException(400, "INVALID_REQUEST", "instances[0] object is required");
        }
        String prompt = first.getString("prompt");
        if (prompt == null || prompt.isBlank()) {
            throw new GwProtocolException(400, "INVALID_REQUEST", "instances[0].prompt is required");
        }
        var refs = new ArrayList<ImagePart>();
        extractGeminiImage(first.getValue("image"), refs);
        extractGeminiImage(first.getValue("referenceImages"), refs);
        JsonObject params = body.getJsonObject("parameters", new JsonObject());
        Integer count = intOrNull(params, "sampleCount");
        if (count == null && routeType == RouteType.IMAGE) count = 1;
        Integer durationSec = parseFlexibleInt(params.getValue("durationSeconds"));
        if (durationSec == null && routeType == RouteType.VIDEO) durationSec = 5;
        String aspectRatio = params.getString("aspectRatio");
        String resolution = params.getString("resolution");
        String quality = params.getString("quality");
        Boolean audio = params.getValue("generateAudio") instanceof Boolean b ? b : null;
        JsonObject vendorOptions = params.getValue("vendorOptions") instanceof JsonObject vo ? vo : null;
        return new CanonicalMediaJobRequest(modelCode, routeType, prompt, List.copyOf(refs),
                count, durationSec, aspectRatio, resolution, quality, audio, vendorOptions);
    }

    static JsonObject encodeUpstreamSubmit(Protocol targetProtocol, String upstreamModel,
                                           CanonicalMediaJobRequest req) {
        return switch (targetProtocol) {
            case OPENAI -> encodeOpenAiSubmit(upstreamModel, req);
            case GEMINI -> encodeGeminiSubmit(req);
            default -> throw new GwProtocolException(400, "UNSUPPORTED_TARGET_PROTOCOL",
                    targetProtocol + " does not support async media jobs");
        };
    }

    static JsonObject encodeOpenAiSubmit(String upstreamModel, CanonicalMediaJobRequest req) {
        var payload = new JsonObject()
                .put("model", upstreamModel)
                .put("prompt", req.prompt());
        if (req.durationSec() != null) payload.put("seconds", String.valueOf(req.durationSec()));
        if (req.resolution() != null) {
            String size = req.resolution();
            if (req.routeType() == RouteType.VIDEO
                    && (req.aspectRatio() == null || "16:9".equals(req.aspectRatio()))) {
                size = switch (size) {
                    case "720p" -> "1280x720";
                    case "1080p" -> "1920x1080";
                    default -> size;
                };
            }
            payload.put("size", size);
        }
        if (req.aspectRatio() != null) payload.put("aspect_ratio", req.aspectRatio());
        if (req.quality() != null) payload.put("quality", req.quality());
        if (req.audio() != null) payload.put("audio", req.audio());
        if (req.count() != null) payload.put("n", req.count());
        if (req.referenceImages() != null && !req.referenceImages().isEmpty()) {
            ImagePart img = req.referenceImages().getFirst();
            if (img.url() != null) {
                payload.put("input_reference", img.url());
            } else if (img.base64Data() != null) {
                String mime = img.mimeType() == null ? "image/png" : img.mimeType();
                payload.put("input_reference", "data:" + mime + ";base64," + img.base64Data());
            }
        }
        if (req.vendorOptions() != null) {
            req.vendorOptions().forEach(e -> {
                if (!payload.containsKey(e.getKey())) payload.put(e.getKey(), e.getValue());
            });
        }
        return payload;
    }

    static JsonObject encodeGeminiSubmit(CanonicalMediaJobRequest req) {
        var instance = new JsonObject().put("prompt", req.prompt());
        if (req.referenceImages() != null && !req.referenceImages().isEmpty()) {
            ImagePart img = req.referenceImages().getFirst();
            if (img.base64Data() != null) {
                instance.put("image", new JsonObject()
                        .put("bytesBase64Encoded", img.base64Data())
                        .put("mimeType", img.mimeType() == null ? "image/png" : img.mimeType()));
            }
        }
        var params = new JsonObject();
        if (req.aspectRatio() != null) params.put("aspectRatio", req.aspectRatio());
        if (req.durationSec() != null) params.put("durationSeconds", req.durationSec());
        if (req.resolution() != null) params.put("resolution", req.resolution());
        if (req.count() != null) params.put("sampleCount", req.count());
        if (req.audio() != null) params.put("generateAudio", req.audio());
        if (req.quality() != null) params.put("quality", req.quality());
        if (req.vendorOptions() != null) {
            req.vendorOptions().forEach(e -> {
                if (!params.containsKey(e.getKey())) params.put(e.getKey(), e.getValue());
            });
        }
        var payload = new JsonObject().put("instances", new JsonArray().add(instance));
        if (!params.isEmpty()) payload.put("parameters", params);
        return payload;
    }

    static String upstreamSubmitPath(Protocol targetProtocol, RouteType routeType, String upstreamModel) {
        return switch (targetProtocol) {
            case OPENAI -> routeType == RouteType.IMAGE ? "/v1/images/generations" : "/v1/videos";
            case GEMINI -> "/v1beta/models/" + urlEncode(upstreamModel) + ":predictLongRunning";
            default -> throw new GwProtocolException(400, "UNSUPPORTED_TARGET_PROTOCOL",
                    targetProtocol + " does not support async media jobs");
        };
    }

    static String upstreamPollPath(Protocol targetProtocol, String upstreamTaskId) {
        return switch (targetProtocol) {
            case OPENAI -> "/v1/videos/" + upstreamTaskId;
            case GEMINI -> {
                String clean = upstreamTaskId.startsWith("/") ? upstreamTaskId.substring(1) : upstreamTaskId;
                yield clean.startsWith("v1beta/") ? "/" + clean : "/v1beta/" + clean;
            }
            default -> throw new GwProtocolException(400, "UNSUPPORTED_TARGET_PROTOCOL",
                    targetProtocol + " does not support async media polling");
        };
    }

    static String extractUpstreamTaskId(Protocol protocol, JsonObject body) {
        if (body == null) return null;
        return switch (protocol) {
            case OPENAI -> {
                if (body.getValue("id") instanceof String id && !id.isBlank()) yield id;
                yield body.getValue("request_id") instanceof String requestId ? requestId : null;
            }
            case GEMINI -> body.getString("name");
            default -> null;
        };
    }

    static UpstreamPollResult decodeUpstreamPoll(Protocol protocol, int httpStatus, JsonObject body,
                                                 int defaultCount, int defaultDurationSec) {
        if (httpStatus >= 400) {
            String msg = extractErrorMessage(body);
            String category = classifyUpstreamError(httpStatus, null, msg);
            return new UpstreamPollResult("FAILED", 0, 0, 0, null, null, null, category, msg);
        }
        if (body == null) {
            return new UpstreamPollResult("FAILED", 0, 0, 0, null, null, null, "UPSTREAM_ERROR", "Empty upstream poll body");
        }
        return switch (protocol) {
            case OPENAI -> decodeOpenAiPoll(body, defaultCount, defaultDurationSec);
            case GEMINI -> decodeGeminiPoll(body, defaultCount, defaultDurationSec);
            default -> new UpstreamPollResult("FAILED", 0, 0, 0, null, null, null,
                    "UPSTREAM_ERROR", "Unsupported upstream protocol");
        };
    }

    private static UpstreamPollResult decodeOpenAiPoll(JsonObject body, int defaultCount, int defaultDurationSec) {
        String rawStatus = body.getString("status", "queued").toLowerCase(Locale.ROOT);
        Integer progress = intOrNull(body, "progress");
        int pct = progress == null ? ("completed".equals(rawStatus) ? 100 : 0) : Math.max(0, Math.min(100, progress));
        return switch (rawStatus) {
            case "queued", "pending" -> new UpstreamPollResult("QUEUED", pct, 0, 0, null, null, null, null, null);
            case "in_progress", "running", "processing" ->
                    new UpstreamPollResult("RUNNING", pct, 0, 0, null, null, null, null, null);
            case "completed", "succeeded", "done" -> {
                Integer actualSec = parseFlexibleInt(body.getValue("seconds"));
                if (actualSec == null) actualSec = parseFlexibleInt(body.getValue("duration"));
                String url = body.getString("url");
                if (url == null) url = body.getString("content_url");
                if (body.getValue("video") instanceof JsonObject video) {
                    if (url == null || url.isBlank()) url = video.getString("url");
                    if (actualSec == null) actualSec = parseFlexibleInt(video.getValue("duration"));
                }
                yield new UpstreamPollResult("SUCCEEDED", 100,
                        Math.max(1, defaultCount), actualSec != null && actualSec > 0 ? actualSec : Math.max(1, defaultDurationSec),
                        url, null, null, null, null);
            }
            case "cancelled", "canceled" ->
                    new UpstreamPollResult("CANCELED", pct, 0, 0, null, null, null, null, "Canceled by upstream");
            default -> {
                JsonObject err = body.getJsonObject("error");
                String code = err != null ? err.getString("code") : body.getString("error_code");
                String msg = err != null ? err.getString("message", "Upstream job failed") : body.getString("message", "Upstream job failed");
                String cat = classifyUpstreamError(500, code, msg);
                yield new UpstreamPollResult("FAILED", pct, 0, 0, null, null, null, cat, msg);
            }
        };
    }

    private static UpstreamPollResult decodeGeminiPoll(JsonObject body, int defaultCount, int defaultDurationSec) {
        boolean done = Boolean.TRUE.equals(body.getBoolean("done"));
        JsonObject meta = body.getJsonObject("metadata", new JsonObject());
        Integer pctObj = intOrNull(meta, "progressPercentage");
        int pct = pctObj == null ? (done ? 100 : 0) : Math.max(0, Math.min(100, pctObj));
        if (!done) {
            String state = meta.getString("state", "");
            String st = "RUNNING".equalsIgnoreCase(state) || pct > 0 ? "RUNNING" : "QUEUED";
            return new UpstreamPollResult(st, pct, 0, 0, null, null, null, null, null);
        }
        if (body.containsKey("error") && body.getValue("error") instanceof JsonObject err) {
            Integer code = intOrNull(err, "code");
            String statusStr = err.getString("status");
            String msg = err.getString("message", "Upstream operation failed");
            String cat = classifyUpstreamError(code != null ? code : 500, statusStr, msg);
            return new UpstreamPollResult("FAILED", pct, 0, 0, null, null, null, cat, msg);
        }
        JsonObject resp = body.getJsonObject("response", new JsonObject());
        String uri = null;
        String b64 = null;
        String mime = null;
        int outCount = 0;
        int outDuration = 0;
        JsonObject genVideo = resp.getJsonObject("generateVideoResponse");
        if (genVideo != null && genVideo.getJsonArray("generatedSamples") != null) {
            JsonArray samples = genVideo.getJsonArray("generatedSamples");
            outCount = samples.size();
            if (!samples.isEmpty() && samples.getValue(0) instanceof JsonObject s) {
                JsonObject v = s.getJsonObject("video", new JsonObject());
                uri = v.getString("uri");
                b64 = v.getString("bytesBase64Encoded");
                mime = v.getString("mimeType");
                Integer sec = parseFlexibleInt(s.getValue("durationSeconds"));
                if (sec != null && sec > 0) outDuration = sec;
            }
        }
        if (uri == null && b64 == null && resp.getJsonArray("generatedVideos") != null) {
            JsonArray videos = resp.getJsonArray("generatedVideos");
            outCount = videos.size();
            if (!videos.isEmpty() && videos.getValue(0) instanceof JsonObject item) {
                JsonObject v = item.getJsonObject("video", item);
                uri = v.getString("uri");
                b64 = v.getString("bytesBase64Encoded");
                mime = v.getString("mimeType");
                Integer sec = parseFlexibleInt(item.getValue("durationSeconds"));
                if (sec != null && sec > 0) outDuration = sec;
            }
        }
        if (uri == null && b64 == null && resp.getJsonArray("predictions") != null) {
            JsonArray preds = resp.getJsonArray("predictions");
            outCount = preds.size();
            if (!preds.isEmpty() && preds.getValue(0) instanceof JsonObject p) {
                b64 = p.getString("bytesBase64Encoded");
                mime = p.getString("mimeType", "image/png");
                uri = p.getString("uri");
            }
        }
        Integer respDur = parseFlexibleInt(resp.getValue("durationSeconds"));
        if (outDuration <= 0 && respDur != null && respDur > 0) outDuration = respDur;
        return new UpstreamPollResult("SUCCEEDED", 100,
                outCount > 0 ? outCount : Math.max(1, defaultCount),
                outDuration > 0 ? outDuration : Math.max(1, defaultDurationSec),
                uri, b64, mime, null, null);
    }

    static String classifyUpstreamError(int httpStatus, String errorCode, String message) {
        String combined = ((errorCode == null ? "" : errorCode) + " " + (message == null ? "" : message))
                .toLowerCase(Locale.ROOT);
        if (combined.contains("safety") || combined.contains("nsfw") || combined.contains("moderation")
                || combined.contains("content_policy") || combined.contains("copyright")
                || combined.contains("blocked") || combined.contains("prohibited")
                || combined.contains("rai_media_filtered")) {
            return "SAFETY_BLOCK";
        }
        if (httpStatus == 408 || httpStatus == 504 || combined.contains("timeout")
                || combined.contains("deadline_exceeded") || combined.contains("timed out")) {
            return "UPSTREAM_TIMEOUT";
        }
        if (httpStatus == 400 || httpStatus == 422 || combined.contains("invalid_argument")
                || combined.contains("unsupported") || combined.contains("invalid_request")) {
            return "VALIDATION";
        }
        return "UPSTREAM_ERROR";
    }

    static JsonObject encodeInboundStatus(Protocol inbound, String jobId, String modelCode,
                                          String status, int progressPct, Instant createdAt,
                                          String errorMessage, String failureCategory) {
        if (inbound == Protocol.GEMINI) {
            boolean done = "SUCCEEDED".equals(status) || "FAILED".equals(status) || "CANCELED".equals(status);
            JsonObject op = new JsonObject()
                    .put("name", "operations/" + jobId)
                    .put("done", done)
                    .put("metadata", new JsonObject()
                            .put("state", status)
                            .put("progressPercentage", progressPct));
            if ("SUCCEEDED".equals(status)) {
                op.put("response", new JsonObject()
                        .put("generatedVideos", new JsonArray().add(new JsonObject()
                                .put("video", new JsonObject().put("uri", "/v1/media/" + jobId + "/content")))));
            } else if ("FAILED".equals(status) || "CANCELED".equals(status)) {
                op.put("error", new JsonObject()
                        .put("code", "CANCELED".equals(status) ? 499 : 500)
                        .put("message", errorMessage == null ? status : errorMessage)
                        .put("status", failureCategory == null ? status : failureCategory));
            }
            return op;
        }
        String openAiStatus = switch (status) {
            case "QUEUED" -> "queued";
            case "RUNNING" -> "in_progress";
            case "SUCCEEDED" -> "completed";
            case "CANCELED" -> "cancelled";
            default -> "failed";
        };
        JsonObject res = new JsonObject()
                .put("id", jobId)
                .put("object", "video")
                .put("model", modelCode)
                .put("status", openAiStatus)
                .put("progress", progressPct)
                .put("created_at", (createdAt == null ? Instant.now() : createdAt).getEpochSecond());
        if ("SUCCEEDED".equals(status)) {
            res.put("content_url", "/v1/media/" + jobId + "/content");
        } else if ("FAILED".equals(status)) {
            res.put("error", new JsonObject()
                    .put("code", failureCategory == null ? "UPSTREAM_ERROR" : failureCategory)
                    .put("message", errorMessage == null ? "Media generation failed" : errorMessage));
        }
        return res;
    }

    private static void extractImagePart(Object raw, List<ImagePart> out) {
        if (raw == null) return;
        if (raw instanceof String s && !s.isBlank()) {
            out.add(parseImageUrl(s));
        } else if (raw instanceof JsonObject obj) {
            String url = obj.getString("url");
            if (url != null && !url.isBlank()) {
                out.add(parseImageUrl(url));
            } else if (obj.getString("b64_json") != null) {
                out.add(new ImagePart(obj.getString("mime_type", "image/png"), obj.getString("b64_json"), null));
            }
        }
    }

    private static void extractGeminiImage(Object raw, List<ImagePart> out) {
        if (raw == null) return;
        if (raw instanceof JsonObject obj) {
            String b64 = obj.getString("bytesBase64Encoded");
            String mime = obj.getString("mimeType", "image/png");
            String uri = obj.getString("gcsUri");
            if (b64 != null) out.add(new ImagePart(mime, b64, null));
            else if (uri != null) out.add(new ImagePart(mime, null, uri));
            else if (obj.getValue("image") != null) extractGeminiImage(obj.getValue("image"), out);
        } else if (raw instanceof JsonArray arr) {
            for (Object item : arr) extractGeminiImage(item, out);
        }
    }

    private static Integer parseFlexibleInt(Object val) {
        if (val instanceof Number n) return n.intValue();
        if (val instanceof String s && !s.isBlank()) {
            try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }

    private static String extractErrorMessage(JsonObject body) {
        if (body == null) return "Upstream error";
        if (body.getValue("error") instanceof JsonObject err) {
            return err.getString("message", err.toString());
        }
        return body.getString("message", "Upstream error");
    }

    private static String urlEncode(String s) {
        return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
    }
}
