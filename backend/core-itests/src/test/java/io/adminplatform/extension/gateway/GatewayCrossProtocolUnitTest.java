package io.adminplatform.extension.gateway;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.SqlClient;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwCanonicalIr.CanonicalStreamEvent.*;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

final class GatewayCrossProtocolUnitTest {
    private static final Provider OA_PROV = new Provider(1, Protocol.OPENAI, "http://oa", "k", Map.of(), true, false, 3000);
    private static final Provider AN_PROV = new Provider(2, Protocol.ANTHROPIC, "http://an", "k", Map.of(), true, false, 3000);
    private static final Provider GM_PROV = new Provider(3, Protocol.GEMINI, "http://gm", "k", Map.of(), true, false, 3000);
    private static final Route ROUTE = new Route(1, "logical-model", "Logical", RouteType.CHAT, 2048,
            GwPricingCalculator.routePrice("TOKEN", 1, 2, null, 0, 0, null));

    @Test void normalizesTheSameUsageOnTheFastPathAndCanonicalPath() {
        assertUsage(OpenAiUpstreamAdapter.INSTANCE, "usage",
                """
                {"prompt_tokens":196,"completion_tokens":5,"prompt_tokens_details":{"cached_tokens":128}}
                """, new CanonicalUsage(68, 5, 0, 128, 0));
        assertUsage(OpenAiUpstreamAdapter.INSTANCE, "usage",
                """
                {"prompt_tokens":100,"completion_tokens":100,"total_tokens":200,
                 "completion_tokens_details":{"reasoning_tokens":60}}
                """, new CanonicalUsage(100, 40, 60, 0, 0));
        assertUsage(OpenAiUpstreamAdapter.INSTANCE, "usage",
                """
                {"prompt_tokens":100,"completion_tokens":40,"total_tokens":200,
                 "completion_tokens_details":{"reasoning_tokens":60}}
                """, new CanonicalUsage(100, 40, 60, 0, 0));
        assertUsage(OpenAiUpstreamAdapter.INSTANCE, "usage",
                """
                {"prompt_tokens":10,"completion_tokens":-4,"total_tokens":-1,
                 "prompt_tokens_details":{"cached_tokens":128},"completion_tokens_details":{"reasoning_tokens":-2}}
                """, new CanonicalUsage(0, 0, 0, 128, 0));
        assertUsage(GeminiUpstreamAdapter.INSTANCE, "usageMetadata",
                """
                {"promptTokenCount":200,"cachedContentTokenCount":120,"candidatesTokenCount":30,"thoughtsTokenCount":50}
                """, new CanonicalUsage(80, 30, 50, 120, 0));
    }

    private static void assertUsage(GwUpstreamAdapter adapter, String field, String usage, CanonicalUsage expected) {
        var body = new JsonObject().put(field, new JsonObject(usage));
        assertEquals(expected, adapter.decodeChatResponse(body, "model").usage());
        String frame = "data: " + body.encode() + "\n\n";
        var decoder = adapter.newStreamDecoder("model");
        assertTrue(decoder.accept(Buffer.buffer(frame)).contains(new UsageUpdate(expected)));
        for (boolean sse : List.of(false, true)) {
            var parser = new GwUsageParser(adapter.protocol(), sse, false);
            parser.accept(Buffer.buffer(sse ? frame : body.encode()));
            parser.finish();
            assertEquals(expected.toPricingUsage(), parser.usage());
        }
    }

    @Test void reconstructsProtocolTotalsForUnaryAndStreamResponses() {
        var usage = new CanonicalUsage(68, 30, 50, 128, 7);
        var response = new CanonicalChatResponse("id", "model", List.of(new TextPart("ok")), FinishReason.STOP, usage);
        var openAi = OpenAiInboundCodec.INSTANCE.encodeChatResponse(response, "model").getJsonObject("usage");
        assertEquals(203, openAi.getInteger("prompt_tokens"));
        assertEquals(80, openAi.getInteger("completion_tokens"));
        assertEquals(283, openAi.getInteger("total_tokens"));
        assertEquals(128, openAi.getJsonObject("prompt_tokens_details").getInteger("cached_tokens"));
        assertEquals(50, openAi.getJsonObject("completion_tokens_details").getInteger("reasoning_tokens"));

        var gemini = GeminiInboundCodec.INSTANCE.encodeChatResponse(response, "model").getJsonObject("usageMetadata");
        assertEquals(203, gemini.getInteger("promptTokenCount"));
        assertEquals(30, gemini.getInteger("candidatesTokenCount"));
        assertEquals(50, gemini.getInteger("thoughtsTokenCount"));
        assertEquals(128, gemini.getInteger("cachedContentTokenCount"));
        assertEquals(283, gemini.getInteger("totalTokenCount"));

        var anthropic = AnthropicInboundCodec.INSTANCE.encodeChatResponse(response, "model").getJsonObject("usage");
        assertEquals(68, anthropic.getInteger("input_tokens"));
        assertEquals(80, anthropic.getInteger("output_tokens"));
        assertEquals(128, anthropic.getInteger("cache_read_input_tokens"));
        assertEquals(7, anthropic.getInteger("cache_creation_input_tokens"));

        var expected = Map.of(Protocol.OPENAI, openAi, Protocol.ANTHROPIC, anthropic, Protocol.GEMINI, gemini);
        for (var protocol : Protocol.values()) {
            var encoder = GwStreamEncoder.create(protocol, "model", true, true);
            encoder.encode(new MessageStart("id", "model", CanonicalUsage.ZERO));
            encoder.encode(new TextDelta("ok"));
            encoder.encode(new UsageUpdate(usage));
            String field = protocol == Protocol.GEMINI ? "usageMetadata" : "usage";
            var streamUsage = encoder.encode(new MessageEnd(FinishReason.STOP)).toString().lines()
                    .filter(line -> line.startsWith("data: {"))
                    .map(line -> new JsonObject(line.substring(6)).getJsonObject(field))
                    .filter(java.util.Objects::nonNull)
                    .findFirst().orElseThrow();
            assertEquals(expected.get(protocol), streamUsage);
        }
    }

    @Test void alignsSystemPromptsAndDefaultMaxTokensForAnthropic() {
        var oaBody = new JsonObject().put("model", "m").put("messages", new JsonArray()
                .add(new JsonObject().put("role", "system").put("content", "sys1"))
                .add(new JsonObject().put("role", "developer").put("content", "sys2"))
                .add(new JsonObject().put("role", "user").put("content", "hello")));
        CanonicalChatRequest req = OpenAiInboundCodec.INSTANCE.decodeChat(oaBody, "m", false);
        assertEquals(2, req.systemParts().size());

        var anTarget = new Target(1, AN_PROV, "claude-test", 1, 100, ROUTE.price());
        JsonObject anOut = AnthropicUpstreamAdapter.INSTANCE.encodeChatRequest(req, anTarget, ROUTE);
        assertEquals("sys1sys2", anOut.getString("system"));
        assertEquals(2048, anOut.getInteger("max_tokens"));

        var gmTarget = new Target(2, GM_PROV, "gemini-test", 1, 100, ROUTE.price());
        JsonObject gmOut = GeminiUpstreamAdapter.INSTANCE.encodeChatRequest(req, gmTarget, ROUTE);
        assertEquals("sys1sys2", gmOut.getJsonObject("systemInstruction").getJsonArray("parts").getJsonObject(0).getString("text"));
    }

    @Test void mergesConsecutiveToolAndSameRoleMessagesForAnthropic() {
        var oaBody = new JsonObject().put("model", "m").put("messages", new JsonArray()
                .add(new JsonObject().put("role", "user").put("content", "first"))
                .add(new JsonObject().put("role", "user").put("content", "second"))
                .add(new JsonObject().put("role", "assistant").put("content", "").put("tool_calls", new JsonArray()
                        .add(new JsonObject().put("id", "c1").put("type", "function")
                                .put("function", new JsonObject().put("name", "weather").put("arguments", "{\"city\":\"BJ\"}")))
                        .add(new JsonObject().put("id", "c2").put("type", "function")
                                .put("function", new JsonObject().put("name", "time").put("arguments", "{}")))))
                .add(new JsonObject().put("role", "tool").put("tool_call_id", "c1").put("content", "sunny"))
                .add(new JsonObject().put("role", "tool").put("tool_call_id", "c2").put("content", "12:00")));
        CanonicalChatRequest req = OpenAiInboundCodec.INSTANCE.decodeChat(oaBody, "m", false);
        JsonObject anOut = AnthropicUpstreamAdapter.INSTANCE.encodeChatRequest(
                req, new Target(1, AN_PROV, "claude", 1, 100, ROUTE.price()), ROUTE);
        JsonArray msgs = anOut.getJsonArray("messages");
        assertEquals(3, msgs.size());
        assertEquals("user", msgs.getJsonObject(0).getString("role"));
        assertEquals(2, msgs.getJsonObject(0).getJsonArray("content").size());
        assertEquals("assistant", msgs.getJsonObject(1).getString("role"));
        assertEquals("user", msgs.getJsonObject(2).getString("role"));
        JsonArray toolResults = msgs.getJsonObject(2).getJsonArray("content");
        assertEquals(2, toolResults.size());
        assertEquals("tool_result", toolResults.getJsonObject(0).getString("type"));
        assertEquals("c1", toolResults.getJsonObject(0).getString("tool_use_id"));
        assertEquals("c2", toolResults.getJsonObject(1).getString("tool_use_id"));
    }

    @Test void resolvesGeminiFunctionResponseNamesAndDeterministicCallIds() {
        var oaBody = new JsonObject().put("model", "m").put("messages", new JsonArray()
                .add(new JsonObject().put("role", "user").put("content", "check"))
                .add(new JsonObject().put("role", "assistant").put("tool_calls", new JsonArray()
                        .add(new JsonObject().put("id", "call_abc").put("type", "function")
                                .put("function", new JsonObject().put("name", "get_weather").put("arguments", "{\"q\":\"SH\"}")))))
                .add(new JsonObject().put("role", "tool").put("tool_call_id", "call_abc").put("content", "25C")));
        CanonicalChatRequest req = OpenAiInboundCodec.INSTANCE.decodeChat(oaBody, "m", false);
        JsonObject gmOut = GeminiUpstreamAdapter.INSTANCE.encodeChatRequest(
                req, new Target(2, GM_PROV, "gemini", 1, 100, ROUTE.price()), ROUTE);
        JsonObject toolResp = gmOut.getJsonArray("contents").getJsonObject(2).getJsonArray("parts")
                .getJsonObject(0).getJsonObject("functionResponse");
        assertEquals("get_weather", toolResp.getString("name"));
        assertEquals("25C", toolResp.getJsonObject("response").getString("content"));

        var gmInbound = new JsonObject().put("contents", new JsonArray()
                .add(new JsonObject().put("role", "model").put("parts", new JsonArray()
                        .add(new JsonObject().put("functionCall", new JsonObject().put("name", "fnA").put("args", new JsonObject())))
                        .add(new JsonObject().put("functionCall", new JsonObject().put("name", "fnB").put("args", new JsonObject()))))));
        CanonicalChatRequest decoded = GeminiInboundCodec.INSTANCE.decodeChat(gmInbound, "m", false);
        List<ContentPart> parts = decoded.messages().getFirst().parts();
        assertEquals("call_0", ((ToolCallPart) parts.get(0)).callId());
        assertEquals("call_1", ((ToolCallPart) parts.get(1)).callId());
    }

    @Test void mapsToolChoiceJsonModeAndImagesAndRejectsInvalidUrls() {
        var oaBody = new JsonObject().put("model", "m")
                .put("tool_choice", new JsonObject().put("type", "function").put("function", new JsonObject().put("name", "my_fn")))
                .put("response_format", new JsonObject().put("type", "json_object"))
                .put("messages", new JsonArray().add(new JsonObject().put("role", "user").put("content", new JsonArray()
                        .add(new JsonObject().put("type", "image_url")
                                .put("image_url", new JsonObject().put("url", "data:image/png;base64,AQID"))))));
        CanonicalChatRequest req = OpenAiInboundCodec.INSTANCE.decodeChat(oaBody, "m", false);
        JsonObject gmOut = GeminiUpstreamAdapter.INSTANCE.encodeChatRequest(
                req, new Target(2, GM_PROV, "gemini", 1, 100, ROUTE.price()), ROUTE);
        assertEquals("ANY", gmOut.getJsonObject("toolConfig").getJsonObject("functionCallingConfig").getString("mode"));
        assertEquals("my_fn", gmOut.getJsonObject("toolConfig").getJsonObject("functionCallingConfig")
                .getJsonArray("allowedFunctionNames").getString(0));
        assertEquals("application/json", gmOut.getJsonObject("generationConfig").getString("responseMimeType"));
        assertEquals("AQID", gmOut.getJsonArray("contents").getJsonObject(0).getJsonArray("parts")
                .getJsonObject(0).getJsonObject("inlineData").getString("data"));

        JsonObject anOut = AnthropicUpstreamAdapter.INSTANCE.encodeChatRequest(
                req, new Target(1, AN_PROV, "claude", 1, 100, ROUTE.price()), ROUTE);
        assertEquals("tool", anOut.getJsonObject("tool_choice").getString("type"));
        assertEquals("my_fn", anOut.getJsonObject("tool_choice").getString("name"));
        assertEquals("AQID", anOut.getJsonArray("messages").getJsonObject(0).getJsonArray("content")
                .getJsonObject(0).getJsonObject("source").getString("data"));

        var badImg = new JsonObject().put("model", "m").put("messages", new JsonArray()
                .add(new JsonObject().put("role", "user").put("content", new JsonArray()
                        .add(new JsonObject().put("type", "image_url")
                                .put("image_url", new JsonObject().put("url", "ftp://invalid/img.png"))))));
        assertThrows(GwProtocolException.class, () -> OpenAiInboundCodec.INSTANCE.decodeChat(badImg, "m", false));
    }

    @Test void geminiPathStripsKeyAndUsageOverwritesCumulativeValues() {
        String path = GeminiUpstreamAdapter.INSTANCE.upstreamPath(RouteType.CHAT, "gemini-2.5-pro", true, "key=secret&foo=bar");
        assertTrue(path.startsWith("/v1beta/models/gemini-2.5-pro:streamGenerateContent?"));
        assertFalse(path.contains("secret"));
        assertTrue(path.contains("alt=sse"));
        assertTrue(path.contains("foo=bar"));

        var decoder = GeminiUpstreamAdapter.INSTANCE.newStreamDecoder("gemini-2.5-pro");
        var events = new ArrayList<CanonicalStreamEvent>();
        String sse = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"hmm\"}]}}],\"usageMetadata\":{\"promptTokenCount\":5,\"candidatesTokenCount\":1}}\r\n\r\n"
                + "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":5,\"candidatesTokenCount\":4,\"thoughtsTokenCount\":2,\"cachedContentTokenCount\":1}}\n\n";
        for (byte b : sse.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            events.addAll(decoder.accept(Buffer.buffer(new byte[]{b})));
        }
        events.addAll(decoder.finish());
        CanonicalUsage lastUsage = events.stream().filter(e -> e instanceof UsageUpdate)
                .map(e -> ((UsageUpdate) e).usage()).reduce((a, b) -> b).orElseThrow();
        assertEquals(new CanonicalUsage(4, 4, 2, 1, 0), lastUsage);
    }

    @Test void anthropicStreamEncoderEnforcesStrictBlockLifecycle() {
        var encoder = GwStreamEncoder.create(Protocol.ANTHROPIC, "claude", true, false);
        var out = new StringBuilder();
        for (CanonicalStreamEvent event : List.of(
                new MessageStart("m1", "claude", new CanonicalUsage(10, 0, 0, 0, 0)),
                new ThinkingDelta("think"),
                new TextDelta("answer"),
                new ToolCallStart(0, "c1", "calc"),
                new ToolCallArgsDelta(0, "{\"x\":1}"),
                new ToolCallEnd(0),
                new UsageUpdate(new CanonicalUsage(10, 15, 0, 0, 0)),
                new MessageEnd(FinishReason.TOOL_CALLS))) {
            out.append(encoder.encode(event).toString());
        }
        String s = out.toString();
        int msgStart = s.indexOf("event: message_start");
        int block0Start = s.indexOf("\"index\":0,\"content_block\":{\"type\":\"thinking\"");
        int block0Stop = s.indexOf("\"type\":\"content_block_stop\",\"index\":0");
        int block1Start = s.indexOf("\"index\":1,\"content_block\":{\"type\":\"text\"");
        int block1Stop = s.indexOf("\"type\":\"content_block_stop\",\"index\":1");
        int block2Start = s.indexOf("\"index\":2,\"content_block\":{\"type\":\"tool_use\"");
        int block2Stop = s.indexOf("\"type\":\"content_block_stop\",\"index\":2");
        int msgDelta = s.indexOf("event: message_delta");
        int msgStop = s.indexOf("event: message_stop");
        assertTrue(msgStart >= 0 && msgStart < block0Start);
        assertTrue(block0Start < block0Stop && block0Stop < block1Start);
        assertTrue(block1Start < block1Stop && block1Stop < block2Start);
        assertTrue(block2Start < block2Stop && block2Stop < msgDelta);
        assertTrue(msgDelta < msgStop);
    }

    @Test void geminiStreamEncoderProducesValidJsonArrayWhenNotAltSse() {
        var encoder = GwStreamEncoder.create(Protocol.GEMINI, "gemini", true, false);
        var out = new StringBuilder();
        for (CanonicalStreamEvent event : List.of(
                new MessageStart("g1", "gemini", null),
                new TextDelta("hello "),
                new TextDelta("world"),
                new UsageUpdate(new CanonicalUsage(3, 2, 0, 0, 0)),
                new MessageEnd(FinishReason.STOP))) {
            out.append(encoder.encode(event).toString());
        }
        JsonArray parsed = new JsonArray(out.toString());
        assertEquals(3, parsed.size());
        assertEquals("hello ", parsed.getJsonObject(0).getJsonArray("candidates").getJsonObject(0)
                .getJsonObject("content").getJsonArray("parts").getJsonObject(0).getString("text"));
        assertEquals(2L, parsed.getJsonObject(2).getJsonObject("usageMetadata").getLong("candidatesTokenCount"));
    }

    @Test void crossProtocolPipelineAndSessionHaveNoSqlDependencies() {
        for (Class<?> type : List.of(GwCrossProtocolPipeline.class, StreamTranscoderSession.class)) {
            for (var field : type.getDeclaredFields()) {
                assertFalse(SqlClient.class.isAssignableFrom(field.getType()), field.toString());
            }
        }
    }
}
