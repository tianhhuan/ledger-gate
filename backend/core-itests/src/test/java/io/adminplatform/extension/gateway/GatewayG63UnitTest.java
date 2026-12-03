package io.adminplatform.extension.gateway;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwCanonicalIr.CanonicalStreamEvent.*;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

final class GatewayG63UnitTest {

    @Test void responsesCodecDecodesInstructionsInputToolsAndJsonSchema() {
        var reqJson = new JsonObject()
                .put("model", "gpt-4o")
                .put("instructions", "Be concise")
                .put("input", new JsonArray()
                        .add(new JsonObject().put("role", "developer").put("content", "Use metric units"))
                        .add(new JsonObject().put("role", "user").put("content", new JsonArray()
                                .add(new JsonObject().put("type", "input_text").put("text", "What is weather?"))
                                .add(new JsonObject().put("type", "input_image")
                                        .put("image_url", "data:image/png;base64,iVBORw0KGgo="))))
                        .add(new JsonObject().put("type", "function_call")
                                .put("call_id", "call_1").put("name", "get_weather").put("arguments", "{\"city\":\"BJ\"}"))
                        .add(new JsonObject().put("type", "function_call_output")
                                .put("call_id", "call_1").put("output", "22C")))
                .put("tools", new JsonArray()
                        .add(new JsonObject().put("type", "function").put("name", "get_weather")
                                .put("description", "Get weather").put("parameters", new JsonObject().put("type", "object")))
                        .add(new JsonObject().put("type", "function").put("function",
                                new JsonObject().put("name", "get_time").put("description", "Get time")
                                        .put("parameters", new JsonObject().put("type", "object")))))
                .put("tool_choice", new JsonObject().put("type", "function").put("name", "get_weather"))
                .put("max_output_tokens", 512)
                .put("temperature", 0.3)
                .put("top_p", 0.9)
                .put("text", new JsonObject().put("format", new JsonObject()
                        .put("type", "json_schema").put("name", "WeatherResp")
                        .put("schema", new JsonObject().put("type", "object"))));

        CanonicalChatRequest req = GwResponsesCodec.INSTANCE.decodeResponses(reqJson, "gpt-4o", true);
        assertTrue(req.stream());
        assertEquals(2, req.systemParts().size());
        assertEquals("Be concise", ((TextPart) req.systemParts().get(0)).text());
        assertEquals("Use metric units", ((TextPart) req.systemParts().get(1)).text());
        assertEquals(3, req.messages().size());
        assertEquals(Role.USER, req.messages().get(0).role());
        assertEquals(2, req.messages().get(0).parts().size());
        assertEquals(Role.ASSISTANT, req.messages().get(1).role());
        assertEquals("get_weather", ((ToolCallPart) req.messages().get(1).parts().getFirst()).name());
        assertEquals(Role.TOOL, req.messages().get(2).role());
        assertEquals("get_weather", ((ToolResultPart) req.messages().get(2).parts().getFirst()).toolName());
        assertEquals(2, req.tools().size());
        assertEquals(ToolChoiceType.SPECIFIC, req.toolChoice().type());
        assertEquals("get_weather", req.toolChoice().name());
        assertEquals(512, req.maxTokens());
        assertEquals(ResponseFormatType.JSON_SCHEMA, req.responseFormat().type());
        assertEquals("WeatherResp", req.responseFormat().schemaName());
    }

    @Test void responsesCodecRejectsPreviousResponseIdForCrossProtocol() {
        var reqJson = new JsonObject()
                .put("model", "gpt-4o")
                .put("previous_response_id", "resp_prev_123")
                .put("input", "hello");
        GwProtocolException ex = assertThrows(GwProtocolException.class,
                () -> GwResponsesCodec.INSTANCE.decodeResponses(reqJson, "gpt-4o", false));
        assertEquals(400, ex.status);
        assertEquals("unsupported_parameter", ex.code);
    }

    @Test void responsesCodecEncodesUnaryAndStreamingWith5DUsage() {
        var usage = new CanonicalUsage(70, 40, 10, 30, 5);
        var resp = new CanonicalChatResponse("chatcmpl-1", "gpt-4o",
                List.of(new ThinkingPart("step 1", null),
                        new TextPart("answer"),
                        new ToolCallPart("call_9", "lookup", "{\"q\":\"x\"}")),
                FinishReason.TOOL_CALLS, usage);
        JsonObject encoded = GwResponsesCodec.INSTANCE.encodeResponsesResponse(resp, "gpt-4o");
        assertTrue(encoded.getString("id").startsWith("resp_"));
        assertEquals("response", encoded.getString("object"));
        assertEquals("completed", encoded.getString("status"));
        assertEquals(3, encoded.getJsonArray("output").size());
        assertEquals("reasoning", encoded.getJsonArray("output").getJsonObject(0).getString("type"));
        assertEquals("message", encoded.getJsonArray("output").getJsonObject(1).getString("type"));
        assertEquals("function_call", encoded.getJsonArray("output").getJsonObject(2).getString("type"));
        JsonObject u = encoded.getJsonObject("usage");
        assertEquals(105L, u.getLong("input_tokens")); // 70 + 30 + 5
        assertEquals(50L, u.getLong("output_tokens")); // 40 + 10
        assertEquals(155L, u.getLong("total_tokens"));
        assertEquals(30L, u.getJsonObject("input_tokens_details").getLong("cached_tokens"));
        assertEquals(10L, u.getJsonObject("output_tokens_details").getLong("reasoning_tokens"));

        var encoder = GwStreamEncoder.create(Protocol.OPENAI, true, "gpt-4o", true, false);
        Buffer sse = Buffer.buffer();
        sse.appendBuffer(encoder.encode(new MessageStart("id1", "gpt-4o", null)));
        sse.appendBuffer(encoder.encode(new ThinkingDelta("think")));
        sse.appendBuffer(encoder.encode(new TextDelta("hi")));
        sse.appendBuffer(encoder.encode(new ToolCallStart(0, "c1", "fn")));
        sse.appendBuffer(encoder.encode(new ToolCallArgsDelta(0, "{\"a\":1}")));
        sse.appendBuffer(encoder.encode(new ToolCallEnd(0)));
        sse.appendBuffer(encoder.encode(new UsageUpdate(usage)));
        sse.appendBuffer(encoder.encode(new MessageEnd(FinishReason.LENGTH)));
        String text = sse.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("event: response.created"));
        assertTrue(text.contains("event: response.in_progress"));
        assertTrue(text.contains("event: response.output_item.added"));
        assertTrue(text.contains("event: response.reasoning_summary_text.delta"));
        assertTrue(text.contains("event: response.content_part.added"));
        assertTrue(text.contains("event: response.output_text.delta"));
        assertTrue(text.contains("event: response.function_call_arguments.delta"));
        assertTrue(text.contains("event: response.output_item.done"));
        assertTrue(text.contains("event: response.completed"));
        assertTrue(text.contains("\"status\":\"incomplete\""));
        assertTrue(text.contains("\"reasoning_tokens\":10"));
    }

    @Test void usageNormalizerAndParserHandleBothChatCompletionsAndResponses() {
        var parserJson = new GwUsageParser(Protocol.OPENAI, false, false);
        parserJson.accept(new JsonObject()
                .put("id", "resp_1")
                .put("usage", new JsonObject()
                        .put("input_tokens", 100)
                        .put("output_tokens", 50)
                        .put("total_tokens", 150)
                        .put("input_tokens_details", new JsonObject().put("cached_tokens", 25))
                        .put("output_tokens_details", new JsonObject().put("reasoning_tokens", 15)))
                .toBuffer());
        parserJson.finish();
        var u1 = parserJson.usage();
        assertNotNull(u1);
        assertEquals(75L, u1.input());
        assertEquals(35L, u1.output());
        assertEquals(15L, u1.reasoning());
        assertEquals(25L, u1.cacheRead());

        var parserSse = new GwUsageParser(Protocol.OPENAI, true, false);
        parserSse.accept(Buffer.buffer("event: response.completed\ndata: " + new JsonObject()
                .put("type", "response.completed")
                .put("response", new JsonObject().put("usage", new JsonObject()
                        .put("input_tokens", 40)
                        .put("output_tokens", 20)
                        .put("total_tokens", 60)
                        .put("input_tokens_details", new JsonObject().put("cached_tokens", 10))
                        .put("output_tokens_details", new JsonObject().put("reasoning_tokens", 5))))
                .encode() + "\n\n"));
        parserSse.finish();
        var u2 = parserSse.usage();
        assertNotNull(u2);
        assertEquals(30L, u2.input());
        assertEquals(15L, u2.output());
        assertEquals(5L, u2.reasoning());
        assertEquals(10L, u2.cacheRead());
    }

    @Test void pricingCalculatorSupportsAudioSecondAnd1kCharsWithOverrides() {
        var sttPrice = GwPricingCalculator.routePrice("PER_AUDIO_SECOND", 0, 0, null, 0, 0,
                new JsonObject().put("unitPriceNanoUsd", "100000"));
        assertEquals(BigInteger.valueOf(150_000L), sttPrice.calculate(GwPricingCalculator.Usage.ZERO, 0, "", "", 1500, 0));
        var sttOverride = sttPrice.override(new JsonObject().put("unitPriceNanoUsd", "50000"));
        assertEquals(BigInteger.valueOf(75_000L), sttOverride.calculate(GwPricingCalculator.Usage.ZERO, 0, "", "", 1500, 0));

        var ttsPrice = GwPricingCalculator.routePrice("PER_1K_CHARS", 0, 0, null, 0, 0,
                new JsonObject().put("unitPriceNanoUsd", "15000000"));
        assertEquals(BigInteger.valueOf(1_920_000L), ttsPrice.calculate(GwPricingCalculator.Usage.ZERO, 0, "", "", 0, 128));
        var ttsOverride = ttsPrice.override(new JsonObject().put("pricingConfigJson",
                new JsonObject().put("unitPriceNanoUsd", "10000000").put("specMultipliers", new JsonArray())));
        assertEquals(BigInteger.valueOf(1_280_000L), ttsOverride.calculate(GwPricingCalculator.Usage.ZERO, 0, "", "", 0, 128));
    }

    @Test void multipartRewriterPreservesBinaryAudioAndComputesWavDuration() {
        byte[] wav = wavPcm(16000, 1, 16, 24000); // 16000 * 1 * 2 = 32000 bytes/sec => 24000 samples (48000 bytes) = 1500 ms
        // Inject 0x00 and 0xFF and fake "--" inside audio payload to verify boundary safety
        wav[44] = 0x00;
        wav[45] = (byte) 0xFF;
        wav[46] = '-';
        wav[47] = '-';

        String boundary = "----TestBoundary123";
        Buffer multipart = Buffer.buffer()
                .appendString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nwhisper-alias\r\n")
                .appendString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"clip.wav\"\r\nContent-Type: audio/wav\r\n\r\n")
                .appendBytes(wav)
                .appendString("\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"language\"\r\n\r\nzh\r\n")
                .appendString("--" + boundary + "--\r\n");

        GwMultipartRewriter rewriter = GwMultipartRewriter.parse("multipart/form-data; boundary=" + boundary, multipart);
        assertEquals("whisper-alias", rewriter.modelCode());
        var est = rewriter.estimateAudioDurationMs();
        assertEquals(1500, est.durationMs());
        assertFalse(est.estimated());

        Buffer rewritten = rewriter.rewriteModel("whisper-1-upstream");
        GwMultipartRewriter parsedRewritten = GwMultipartRewriter.parse("multipart/form-data; boundary=" + boundary, rewritten);
        assertEquals("whisper-1-upstream", parsedRewritten.modelCode());
        // Verify rewritten payload preserves exact WAV binary bytes
        int wavIdx = indexOfBytes(rewritten.getBytes(), wav);
        assertTrue(wavIdx > 0);
        assertTrue(rewritten.toString(StandardCharsets.ISO_8859_1).contains("name=\"language\"\r\n\r\nzh"));

        // Non-WAV heuristic fallback marks estimated = true
        byte[] mp3 = new byte[32_000];
        Buffer mp3Multipart = Buffer.buffer()
                .appendString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nwhisper-alias\r\n")
                .appendString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"clip.mp3\"\r\nContent-Type: audio/mpeg\r\n\r\n")
                .appendBytes(mp3)
                .appendString("\r\n--" + boundary + "--\r\n");
        var mp3Est = GwMultipartRewriter.parse("multipart/form-data; boundary=" + boundary, mp3Multipart).estimateAudioDurationMs();
        assertEquals(2000, mp3Est.durationMs());
        assertTrue(mp3Est.estimated());
    }

    @Test void upstreamAdapterSupportAndRouteInferenceMatchG63Spec() {
        assertTrue(OpenAiUpstreamAdapter.INSTANCE.supports(RouteType.AUDIO_STT));
        assertTrue(OpenAiUpstreamAdapter.INSTANCE.supports(RouteType.AUDIO_TTS));
        assertFalse(AnthropicUpstreamAdapter.INSTANCE.supports(RouteType.AUDIO_STT));
        assertFalse(AnthropicUpstreamAdapter.INSTANCE.supports(RouteType.AUDIO_TTS));
        assertFalse(GeminiUpstreamAdapter.INSTANCE.supports(RouteType.AUDIO_STT));
        assertFalse(GeminiUpstreamAdapter.INSTANCE.supports(RouteType.AUDIO_TTS));

        assertEquals("AUDIO_STT", GwProviders.inferRouteType("whisper-1"));
        assertEquals("AUDIO_STT", GwProviders.inferRouteType("gpt-4o-transcribe"));
        assertEquals("AUDIO_TTS", GwProviders.inferRouteType("tts-1-hd"));
        assertEquals("AUDIO_TTS", GwProviders.inferRouteType("speech-model"));
        assertEquals("EMBEDDING", GwProviders.inferRouteType("text-embedding-3-small"));
        assertEquals("IMAGE", GwProviders.inferRouteType("dall-e-3"));
        assertEquals("VIDEO", GwProviders.inferRouteType("veo-2.0"));
        assertEquals("CHAT", GwProviders.inferRouteType("gpt-4o"));
    }

    static byte[] wavPcm(int sampleRate, int channels, int bitsPerSample, int sampleCount) {
        int dataSize = sampleCount * channels * (bitsPerSample / 8);
        int byteRate = sampleRate * channels * (bitsPerSample / 8);
        int blockAlign = channels * (bitsPerSample / 8);
        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(36 + dataSize);
        buf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buf.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16);
        buf.putShort((short) 1);
        buf.putShort((short) channels);
        buf.putInt(sampleRate);
        buf.putInt(byteRate);
        buf.putShort((short) blockAlign);
        buf.putShort((short) bitsPerSample);
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(dataSize);
        return buf.array();
    }

    private static int indexOfBytes(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
