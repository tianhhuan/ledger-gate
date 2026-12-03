package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

import static io.adminplatform.extension.gateway.GwCanonicalIr.CanonicalMediaJobRequest;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

final class GatewayMediaUnitTest {
    @Test
    void pricingCalculatorSupportsPerVideoSecondAndPerJobMultipliers() {
        JsonObject videoCfg = new JsonObject()
                .put("unitPriceNanoUsd", "100000000") // $0.10 / sec
                .put("specMultipliers", new JsonArray()
                        .add(new JsonObject().put("specCode", "1080p:audio").put("multiplier", "2.0"))
                        .add(new JsonObject().put("specCode", "1080p").put("multiplier", "1.5"))
                        .add(new JsonObject().put("specCode", "audio").put("multiplier", "1.25"))
                        .add(new JsonObject().put("specCode", "default").put("multiplier", "1.0")));
        GwPricingCalculator.Price routePrice = GwPricingCalculator.routePrice(
                "PER_VIDEO_SECOND", 0, 0, null, 0, 0, videoCfg);
        Route videoRoute = new Route(1L, "veo-2", "Veo 2", RouteType.VIDEO, 0, routePrice);

        JsonObject upstreamOverride = new JsonObject().put("pricingConfigJson", new JsonObject()
                .put("unitPriceNanoUsd", "50000000")
                .put("specMultipliers", new JsonArray()
                        .add(new JsonObject().put("specCode", "1080p:audio").put("multiplier", "2.0"))));
        Provider provider = new Provider(1L, Protocol.OPENAI, "http://localhost", "k", java.util.Map.of(), true, false, 3000);
        Target target = new Target(1L, provider, "sora-2", 10, 100, routePrice.override(upstreamOverride));

        // 10s * $0.10 * 2.0 (1080p:audio) = $2.00 = 2_000_000_000 nanoUSD
        var spec = GwPricingCalculator.MediaSpec.forVideo(10, "1080p", true);
        assertEquals(BigInteger.valueOf(2_000_000_000L),
                GwPricingCalculator.estimateMediaJobCost(videoRoute, target, spec));

        // Actual 6s -> billed $1.20, upstream $0.60
        var actual = GwPricingCalculator.calculateActualMediaJobCost(videoRoute, target, 1, 6, spec);
        assertEquals(BigInteger.valueOf(1_200_000_000L), actual.billedNanoUsd());
        assertEquals(BigInteger.valueOf(600_000_000L), actual.upstreamCostNanoUsd());

        // Fallback to resolution-only multiplier (1080p -> 1.5x)
        var noAudioSpec = GwPricingCalculator.MediaSpec.forVideo(4, "1080p", false);
        assertEquals(BigInteger.valueOf(600_000_000L),
                GwPricingCalculator.estimateMediaJobCost(videoRoute, target, noAudioSpec));

        // PER_JOB mode
        JsonObject jobCfg = new JsonObject()
                .put("unitPriceNanoUsd", "500000000")
                .put("specMultipliers", new JsonArray()
                        .add(new JsonObject().put("specCode", "hd").put("multiplier", "1.5")));
        Route jobRoute = new Route(2L, "job-model", "Job Model", RouteType.IMAGE, 0,
                GwPricingCalculator.routePrice("PER_JOB", 0, 0, null, 0, 0, jobCfg));
        assertEquals(BigInteger.valueOf(750_000_000L),
                GwPricingCalculator.estimateMediaJobCost(jobRoute, null,
                        GwPricingCalculator.MediaSpec.forImage(3, "1024x1024", "hd")));
    }

    @Test
    void classifiesFourUpstreamFailureCategories() {
        assertEquals("SAFETY_BLOCK", GwMediaCodec.classifyUpstreamError(400, "content_policy_violation", "NSFW content"));
        assertEquals("SAFETY_BLOCK", GwMediaCodec.classifyUpstreamError(200, "RAI_MEDIA_FILTERED", "Blocked by safety"));
        assertEquals("UPSTREAM_TIMEOUT", GwMediaCodec.classifyUpstreamError(504, null, "Gateway timeout"));
        assertEquals("UPSTREAM_TIMEOUT", GwMediaCodec.classifyUpstreamError(500, "DEADLINE_EXCEEDED", "Request timed out"));
        assertEquals("VALIDATION", GwMediaCodec.classifyUpstreamError(400, "INVALID_ARGUMENT", "Unsupported resolution"));
        assertEquals("UPSTREAM_ERROR", GwMediaCodec.classifyUpstreamError(500, "INTERNAL", "Backend crash"));
    }

    @Test
    void preventsPathTraversalInMediaCacheStorage() {
        Path base = Path.of("/tmp/gw-media-cache-test");
        Path valid = GwMediaStorage.resolveSafePath(base, "abc123def456.mp4");
        assertEquals(base.toAbsolutePath().normalize().resolve("abc123def456.mp4"), valid);

        assertThrows(IllegalArgumentException.class, () -> GwMediaStorage.resolveSafePath(base, "../etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> GwMediaStorage.resolveSafePath(base, "sub/file.mp4"));
        assertThrows(IllegalArgumentException.class, () -> GwMediaStorage.resolveSafePath(base, "..\\secret.mp4"));
        assertThrows(IllegalArgumentException.class, () -> GwMediaStorage.resolveSafePath(base, ""));
    }

    @Test
    void bidirectionalMediaCodecRoundTripsAndStripsPromptFromSpecJson() {
        JsonObject openAiIn = new JsonObject()
                .put("model", "veo-2")
                .put("prompt", "secret prompt text")
                .put("seconds", "8")
                .put("resolution", "1080p")
                .put("aspect_ratio", "16:9")
                .put("audio", true)
                .put("input_reference", "data:image/png;base64,AAAA");
        CanonicalMediaJobRequest irFromOpenAi = GwMediaCodec.decodeInbound(Protocol.OPENAI, RouteType.VIDEO, "veo-2", openAiIn);
        assertEquals("secret prompt text", irFromOpenAi.prompt());
        assertEquals(8, irFromOpenAi.durationSec());
        assertEquals("1080p", irFromOpenAi.resolution());
        assertEquals(Boolean.TRUE, irFromOpenAi.audio());
        assertEquals(1, irFromOpenAi.referenceImages().size());

        JsonObject specJson = irFromOpenAi.toSpecJson();
        assertFalse(specJson.encode().contains("secret prompt text"));
        assertFalse(specJson.encode().contains("AAAA"));
        assertEquals(8, specJson.getInteger("durationSec"));

        JsonObject geminiOut = GwMediaCodec.encodeUpstreamSubmit(Protocol.GEMINI, "veo-2.0-generate", irFromOpenAi);
        assertEquals("secret prompt text", geminiOut.getJsonArray("instances").getJsonObject(0).getString("prompt"));
        assertEquals(8, geminiOut.getJsonObject("parameters").getInteger("durationSeconds"));
        assertEquals("1080p", geminiOut.getJsonObject("parameters").getString("resolution"));
        assertEquals(Boolean.TRUE, geminiOut.getJsonObject("parameters").getBoolean("generateAudio"));

        CanonicalMediaJobRequest irFromGemini = GwMediaCodec.decodeInbound(Protocol.GEMINI, RouteType.VIDEO, "veo-2", geminiOut);
        JsonObject openAiOut = GwMediaCodec.encodeUpstreamSubmit(Protocol.OPENAI, "sora-2", irFromGemini);
        assertEquals("sora-2", openAiOut.getString("model"));
        assertEquals("8", openAiOut.getString("seconds"));
        assertEquals("1920x1080", openAiOut.getString("size"));
        assertEquals(Boolean.TRUE, openAiOut.getBoolean("audio"));
    }

    @Test
    void openAiVideoEncodes720pAndPreservesExplicitDimensions() {
        var body = new JsonObject().put("prompt", "A quiet lake").put("seconds", 5).put("size", "720p");
        var request = GwMediaCodec.decodeOpenAi(RouteType.VIDEO, "grok-imagine-video", body);
        var upstream = GwMediaCodec.encodeUpstreamSubmit(Protocol.OPENAI, "grok-imagine-video", request);
        assertEquals("1280x720", upstream.getString("size"));
        assertEquals("5", upstream.getString("seconds"));

        body.put("size", "1696x960");
        request = GwMediaCodec.decodeOpenAi(RouteType.VIDEO, "grok-imagine-video", body);
        upstream = GwMediaCodec.encodeUpstreamSubmit(Protocol.OPENAI, "grok-imagine-video", request);
        assertEquals("1696x960", upstream.getString("size"));
    }

    @Test
    void decodesCpaVideoSubmissionAndCompletedPoll() {
        var submission = new JsonObject().put("request_id", "cpa-task");
        assertEquals("cpa-task", GwMediaCodec.extractUpstreamTaskId(Protocol.OPENAI, submission));
        submission.put("id", "openai-task");
        assertEquals("openai-task", GwMediaCodec.extractUpstreamTaskId(Protocol.OPENAI, submission));

        var completed = new JsonObject().put("status", "done").put("video",
                new JsonObject().put("url", "https://media.example/video.mp4").put("duration", 5));
        var poll = GwMediaCodec.decodeUpstreamPoll(Protocol.OPENAI, 200, completed, 1, 8);
        assertEquals("SUCCEEDED", poll.status());
        assertEquals(100, poll.progressPct());
        assertEquals(5, poll.outputDurationSec());
        assertEquals("https://media.example/video.mp4", poll.upstreamContentUrl());
    }
}
