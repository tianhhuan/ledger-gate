package io.adminplatform.extension.gateway;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.SqlClient;
import org.junit.jupiter.api.Test;
import java.math.BigInteger;
import java.util.List;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol.*;
import static io.adminplatform.extension.gateway.GwPricingCalculator.*;
import static org.junit.jupiter.api.Assertions.*;

final class GatewayDataPlaneUnitTest {
    @Test void pricesFiveDimensionsWithExactMultiplicationAndReasoningFallback() {
        var usage = new Usage(10, 20, 3, 4, 5);
        var fallback = routePrice("TOKEN", 1_000_000, 2_000_000, null, 3_000_000, 4_000_000, null);
        assertEquals(BigInteger.valueOf(88), fallback.calculate(usage, 0, "", ""));
        var priced = fallback.override(new JsonObject().put("reasoningPriceNanoUsdPerMillionTokens", "5000000"));
        assertEquals(BigInteger.valueOf(97), priced.calculate(usage, 0, "", ""));
        var override = fallback.override(new JsonObject().put("outputPriceNanoUsdPerMillionTokens", "3000000"));
        assertEquals(BigInteger.valueOf(111), override.calculate(usage, 0, "", ""));
        assertSame(fallback, fallback.override(null));
        var large = routePrice("TOKEN", Long.MAX_VALUE, 0, null, 0, 0, null);
        assertEquals(BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.valueOf(Long.MAX_VALUE))
                        .divide(BigInteger.valueOf(1_000_000)),
                large.calculate(new Usage(Long.MAX_VALUE, 0, 0, 0, 0), 0, "", ""));
    }

    @Test void billsCachedPromptTokensOnlyAtTheCacheReadPrice() {
        var price = routePrice("TOKEN", 2_000_000_000, 6_000_000_000L, 6_000_000_000L,
                500_000_000, 2_500_000_000L, null);
        var parser = new GwUsageParser(OPENAI, false, false);
        feedBytewise(parser, """
                {"usage":{"prompt_tokens":196,"completion_tokens":5,"prompt_tokens_details":{"cached_tokens":128}}}
                """);
        assertEquals(new Usage(68, 5, 0, 128, 0), parser.usage());
        assertEquals(BigInteger.valueOf(230_000), price.calculate(parser.usage(), 0, "", ""));
        assertEquals(BigInteger.valueOf(547_500), price.calculate(new Usage(68, 5, 50, 128, 7), 0, "", ""));
    }

    @Test void imagePricingUsesExactSpecMultiplierAndUpstreamOverride() {
        var config = new JsonObject().put("unitPriceNanoUsd", "100").put("specMultipliers",
                new JsonArray().add(new JsonObject().put("specCode", "1024x1024:hd").put("multiplier", "1.25")));
        var price = routePrice("PER_IMAGE", 0, 0, null, 0, 0, config);
        assertEquals(BigInteger.valueOf(375), price.calculate(Usage.ZERO, 3, "1024x1024", "hd"));
        assertEquals(BigInteger.valueOf(300), price.calculate(Usage.ZERO, 3, "1024x1024", "standard"));
        var upstream = price.override(new JsonObject().put("pricingConfigJson", config.copy().put("unitPriceNanoUsd", "40")));
        assertEquals(BigInteger.valueOf(150), upstream.calculate(Usage.ZERO, 3, "1024x1024", "hd"));
    }

    @Test void openAiSseUsesLastUsageFrameAndIgnoresDone() {
        var parser = new GwUsageParser(OPENAI, true, false);
        feedBytewise(parser, "data: {\"choices\":[{\"delta\":\"写\"}]}\r\n\r\n"
                + "data: {\"usage\":{\"prompt_tokens\":2}}\r\r"
                + "data: {\"usage\":{\"prompt_tokens\":7,\n"
                + "data: \"completion_tokens\":4,\"completion_tokens_details\":{\"reasoning_tokens\":3},"
                + "\"prompt_tokens_details\":{\"cached_tokens\":1}}}\n\n"
                + "data: [DONE]\n\n");
        assertEquals(new Usage(6, 1, 3, 1, 0), parser.usage());
    }

    @Test void anthropicSseMergesStartAndLatestDelta() {
        var parser = new GwUsageParser(ANTHROPIC, true, false);
        parser.accept(Buffer.buffer("event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{"
                + "\"input_tokens\":11,\"cache_read_input_tokens\":8,\"cache_creation_input_tokens\":2,\"output_tokens\":1}}}\n\n"
                + "data: {\"type\":\"message_delta\",\"usa"));
        parser.accept(Buffer.buffer("ge\":{\"output_tokens\":4}}\n\n"
                + "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":9}}"));
        parser.finish();
        assertEquals(new Usage(11, 9, 0, 8, 2), parser.usage());
    }

    @Test void geminiUsageReplacesCumulativeValuesForSseAndJsonArrays() {
        String first = "{\"usageMetadata\":{\"promptTokenCount\":3,\"candidatesTokenCount\":2}}";
        String last = "{\"usageMetadata\":{\"promptTokenCount\":3,\"candidatesTokenCount\":4,"
                + "\"thoughtsTokenCount\":2,\"cachedContentTokenCount\":1}}";
        for (boolean sse : List.of(true, false)) {
            var parser = new GwUsageParser(GEMINI, sse, false);
            feedBytewise(parser, sse ? "data: " + first + "\n\ndata: " + last + "\n\n" : "[" + first + "," + last + "]");
            assertEquals(new Usage(2, 4, 2, 1, 0), parser.usage());
        }
    }

    @Test void incrementallyParsesOnlyTopLevelUsageAndCountsImageObjects() {
        var parser = new GwUsageParser(OPENAI, false, false);
        feedBytewise(parser, "{\"choices\":[{\"usage\":{\"prompt_tokens\":999}}],\"usage\":{"
                + "\"prompt_tokens\":11,\"completion_tokens\":9,\"prompt_tokens_details\":{\"cached_tokens\":5}}}");
        assertEquals(new Usage(6, 9, 0, 5, 0), parser.usage());
        var images = new GwUsageParser(OPENAI, false, true);
        feedBytewise(images, "{\"data\":[{\"url\":\"one\"},{\"b64_json\":\"two\"}],\"created\":4}");
        assertEquals(2L, images.images());
    }

    @Test void formatsErrorsInEachClientProtocol() {
        for (int status : List.of(401, 403, 429, 501, 502, 503)) {
            assertEquals("CODE", GwErrors.body(OPENAI, status, "CODE", "message").getJsonObject("error").getString("code"));
            assertEquals("error", GwErrors.body(ANTHROPIC, status, "CODE", "message").getString("type"));
            assertEquals(status, GwErrors.body(GEMINI, status, "CODE", "message").getJsonObject("error").getInteger("code"));
        }
        assertEquals("UNIMPLEMENTED", GwErrors.body(GEMINI, 501, "CODE", "message").getJsonObject("error").getString("status"));
        assertEquals("rate_limit_error", GwErrors.body(ANTHROPIC, 429, "CODE", "message").getJsonObject("error").getString("type"));
    }

    @Test void queryForwardingRemovesEveryKeyAndRetainsOtherParametersInOrder() {
        assertEquals("?alt=sse&x=a%26b&x=c", GwFastPath.forwardQuery("key=one&alt=sse&%6bey=two;x=a%26b&KEY=three&x=c"));
    }

    @Test void hotPathObjectsHaveNoSqlClientDependency() {
        for (Class<?> type : List.of(GwDataPlane.class, GwExecutionEngine.class, GwRateLimitAndBudgetService.class,
                GwFastPath.class, GwCircuitBreaker.class, GwRouteSelector.class, GwExchange.class)) {
            for (var field : type.getDeclaredFields()) {
                assertFalse(SqlClient.class.isAssignableFrom(field.getType()), field.toString());
            }
        }
    }

    private static void feedBytewise(GwUsageParser parser, String data) {
        for (byte value : data.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            parser.accept(Buffer.buffer(new byte[]{value}));
        }
        parser.finish();
    }
}
