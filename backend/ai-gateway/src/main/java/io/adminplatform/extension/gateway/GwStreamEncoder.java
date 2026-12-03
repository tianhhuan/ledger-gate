package io.adminplatform.extension.gateway;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;
import static io.adminplatform.extension.gateway.GwCanonicalIr.CanonicalStreamEvent.*;
import static io.adminplatform.extension.gateway.GwCodecSupport.parseJsonObject;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol;

interface GwStreamEncoder {
    String contentType();

    Buffer encode(CanonicalStreamEvent event);

    static GwStreamEncoder create(Protocol protocol, String inboundModel, boolean includeUsage, boolean geminiAltSse) {
        return create(protocol, false, inboundModel, includeUsage, geminiAltSse);
    }

    static GwStreamEncoder create(Protocol protocol, boolean responsesApi, String inboundModel,
                                  boolean includeUsage, boolean geminiAltSse) {
        if (responsesApi) return new GwResponsesCodec.ResponsesStreamEncoder(inboundModel);
        return switch (protocol) {
            case OPENAI -> new OpenAiStreamEncoder(inboundModel, includeUsage);
            case ANTHROPIC -> new AnthropicStreamEncoder(inboundModel);
            case GEMINI -> new GeminiStreamEncoder(geminiAltSse);
        };
    }

    final class OpenAiStreamEncoder implements GwStreamEncoder {
        private final String id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "");
        private final long created = Instant.now().getEpochSecond();
        private final String model;
        private final boolean includeUsage;
        private boolean roleSent;
        private CanonicalUsage latestUsage;

        OpenAiStreamEncoder(String model, boolean includeUsage) {
            this.model = model;
            this.includeUsage = includeUsage;
        }

        @Override public String contentType() { return "text/event-stream; charset=utf-8"; }

        @Override
        public Buffer encode(CanonicalStreamEvent event) {
            Buffer out = Buffer.buffer();
            switch (event) {
                case MessageStart ms -> {
                    if (ms.initialUsage() != null) latestUsage = ms.initialUsage();
                }
                case ThinkingDelta td -> {
                    ensureRole(out);
                    appendFrame(out, chunk(new JsonObject().put("reasoning_content", td.text()), null));
                }
                case TextDelta td -> {
                    ensureRole(out);
                    appendFrame(out, chunk(new JsonObject().put("content", td.text()), null));
                }
                case ToolCallStart tcs -> {
                    ensureRole(out);
                    var tc = new JsonObject().put("index", tcs.callIndex()).put("id", tcs.callId())
                            .put("type", "function")
                            .put("function", new JsonObject().put("name", tcs.name()).put("arguments", ""));
                    appendFrame(out, chunk(new JsonObject().put("tool_calls", new JsonArray().add(tc)), null));
                }
                case ToolCallArgsDelta tcad -> {
                    ensureRole(out);
                    var tc = new JsonObject().put("index", tcad.callIndex())
                            .put("function", new JsonObject().put("arguments", tcad.argsDelta()));
                    appendFrame(out, chunk(new JsonObject().put("tool_calls", new JsonArray().add(tc)), null));
                }
                case ToolCallEnd ignored -> {}
                case UsageUpdate uu -> latestUsage = uu.usage();
                case MessageEnd me -> {
                    ensureRole(out);
                    appendFrame(out, chunk(new JsonObject(), OpenAiInboundCodec.mapFinishReason(me.finishReason())));
                    if (includeUsage && latestUsage != null) {
                        var usageChunk = baseChunk().put("choices", new JsonArray())
                                .put("usage", OpenAiInboundCodec.encodeUsage(latestUsage));
                        appendFrame(out, usageChunk);
                    }
                    out.appendString("data: [DONE]\n\n");
                }
            }
            return out;
        }

        private void ensureRole(Buffer out) {
            if (!roleSent) {
                roleSent = true;
                appendFrame(out, chunk(new JsonObject().put("role", "assistant"), null));
            }
        }

        private JsonObject baseChunk() {
            return new JsonObject().put("id", id).put("object", "chat.completion.chunk")
                    .put("created", created).put("model", model);
        }

        private JsonObject chunk(JsonObject delta, String finishReason) {
            var choice = new JsonObject().put("index", 0).put("delta", delta);
            if (finishReason == null) choice.putNull("finish_reason");
            else choice.put("finish_reason", finishReason);
            return baseChunk().put("choices", new JsonArray().add(choice));
        }

        private static void appendFrame(Buffer out, JsonObject json) {
            out.appendString("data: ").appendBuffer(json.toBuffer()).appendString("\n\n");
        }
    }

    final class AnthropicStreamEncoder implements GwStreamEncoder {
        private final String msgId = "msg_" + UUID.randomUUID().toString().replace("-", "");
        private final String model;
        private boolean started;
        private String openBlockType;
        private int openBlockIndex = -1;
        private int openToolCallIndex = -1;
        private CanonicalUsage latestUsage = CanonicalUsage.ZERO;

        AnthropicStreamEncoder(String model) {
            this.model = model;
        }

        @Override public String contentType() { return "text/event-stream; charset=utf-8"; }

        @Override
        public Buffer encode(CanonicalStreamEvent event) {
            Buffer out = Buffer.buffer();
            switch (event) {
                case MessageStart ms -> {
                    if (ms.initialUsage() != null) latestUsage = ms.initialUsage();
                    ensureStarted(out);
                }
                case ThinkingDelta td -> {
                    ensureStarted(out);
                    if (!"thinking".equals(openBlockType)) {
                        closeOpenBlock(out);
                        openBlockIndex++;
                        openBlockType = "thinking";
                        appendEvent(out, "content_block_start", new JsonObject()
                                .put("type", "content_block_start").put("index", openBlockIndex)
                                .put("content_block", new JsonObject().put("type", "thinking").put("thinking", "")));
                    }
                    appendEvent(out, "content_block_delta", new JsonObject()
                            .put("type", "content_block_delta").put("index", openBlockIndex)
                            .put("delta", new JsonObject().put("type", "thinking_delta").put("thinking", td.text())));
                }
                case TextDelta td -> {
                    ensureStarted(out);
                    if (!"text".equals(openBlockType)) {
                        closeOpenBlock(out);
                        openBlockIndex++;
                        openBlockType = "text";
                        appendEvent(out, "content_block_start", new JsonObject()
                                .put("type", "content_block_start").put("index", openBlockIndex)
                                .put("content_block", new JsonObject().put("type", "text").put("text", "")));
                    }
                    appendEvent(out, "content_block_delta", new JsonObject()
                            .put("type", "content_block_delta").put("index", openBlockIndex)
                            .put("delta", new JsonObject().put("type", "text_delta").put("text", td.text())));
                }
                case ToolCallStart tcs -> {
                    ensureStarted(out);
                    closeOpenBlock(out);
                    openBlockIndex++;
                    openBlockType = "tool_use";
                    openToolCallIndex = tcs.callIndex();
                    appendEvent(out, "content_block_start", new JsonObject()
                            .put("type", "content_block_start").put("index", openBlockIndex)
                            .put("content_block", new JsonObject().put("type", "tool_use")
                                    .put("id", tcs.callId()).put("name", tcs.name()).put("input", new JsonObject())));
                }
                case ToolCallArgsDelta tcad -> {
                    if ("tool_use".equals(openBlockType) && openToolCallIndex == tcad.callIndex()) {
                        appendEvent(out, "content_block_delta", new JsonObject()
                                .put("type", "content_block_delta").put("index", openBlockIndex)
                                .put("delta", new JsonObject().put("type", "input_json_delta").put("partial_json", tcad.argsDelta())));
                    }
                }
                case ToolCallEnd tce -> {
                    if ("tool_use".equals(openBlockType) && openToolCallIndex == tce.callIndex()) {
                        closeOpenBlock(out);
                    }
                }
                case UsageUpdate uu -> latestUsage = uu.usage();
                case MessageEnd me -> {
                    ensureStarted(out);
                    closeOpenBlock(out);
                    appendEvent(out, "message_delta", new JsonObject()
                            .put("type", "message_delta")
                            .put("delta", new JsonObject()
                                    .put("stop_reason", AnthropicInboundCodec.mapStopReason(me.finishReason()))
                                    .putNull("stop_sequence"))
                            .put("usage", AnthropicInboundCodec.encodeUsage(latestUsage)));
                    appendEvent(out, "message_stop", new JsonObject().put("type", "message_stop"));
                }
            }
            return out;
        }

        private void ensureStarted(Buffer out) {
            if (started) return;
            started = true;
            var msg = new JsonObject().put("id", msgId).put("type", "message").put("role", "assistant")
                    .put("model", model).put("content", new JsonArray()).putNull("stop_reason").putNull("stop_sequence")
                    .put("usage", AnthropicInboundCodec.encodeUsage(latestUsage));
            appendEvent(out, "message_start", new JsonObject().put("type", "message_start").put("message", msg));
        }

        private void closeOpenBlock(Buffer out) {
            if (openBlockType == null) return;
            appendEvent(out, "content_block_stop", new JsonObject()
                    .put("type", "content_block_stop").put("index", openBlockIndex));
            openBlockType = null;
            openToolCallIndex = -1;
        }

        private static void appendEvent(Buffer out, String name, JsonObject data) {
            out.appendString("event: ").appendString(name).appendString("\n")
                    .appendString("data: ").appendBuffer(data.toBuffer()).appendString("\n\n");
        }
    }

    final class GeminiStreamEncoder implements GwStreamEncoder {
        private static final class ToolBuffer {
            final String name;
            final StringBuilder args = new StringBuilder();
            ToolBuffer(String name) { this.name = name; }
        }

        private final boolean altSse;
        private final Map<Integer, ToolBuffer> tools = new LinkedHashMap<>();
        private CanonicalUsage latestUsage;
        private boolean arrayOpened;
        private boolean ended;

        GeminiStreamEncoder(boolean altSse) {
            this.altSse = altSse;
        }

        @Override
        public String contentType() {
            return altSse ? "text/event-stream; charset=utf-8" : "application/json; charset=utf-8";
        }

        @Override
        public Buffer encode(CanonicalStreamEvent event) {
            Buffer out = Buffer.buffer();
            switch (event) {
                case MessageStart ms -> {
                    if (ms.initialUsage() != null) latestUsage = ms.initialUsage();
                }
                case ThinkingDelta td -> writeFrame(out, candidateFrame(
                        new JsonArray().add(new JsonObject().put("thought", true).put("text", td.text())), null, null));
                case TextDelta td -> writeFrame(out, candidateFrame(
                        new JsonArray().add(new JsonObject().put("text", td.text())), null, null));
                case ToolCallStart tcs -> tools.put(tcs.callIndex(), new ToolBuffer(tcs.name()));
                case ToolCallArgsDelta tcad -> {
                    ToolBuffer tb = tools.get(tcad.callIndex());
                    if (tb != null) tb.args.append(tcad.argsDelta());
                }
                case ToolCallEnd tce -> {
                    ToolBuffer tb = tools.remove(tce.callIndex());
                    if (tb != null) {
                        var part = new JsonObject().put("functionCall",
                                new JsonObject().put("name", tb.name).put("args", parseJsonObject(tb.args.toString())));
                        writeFrame(out, candidateFrame(new JsonArray().add(part), null, null));
                    }
                }
                case UsageUpdate uu -> latestUsage = uu.usage();
                case MessageEnd me -> {
                    if (ended) return out;
                    ended = true;
                    var parts = new JsonArray();
                    for (ToolBuffer tb : tools.values()) {
                        parts.add(new JsonObject().put("functionCall",
                                new JsonObject().put("name", tb.name).put("args", parseJsonObject(tb.args.toString()))));
                    }
                    tools.clear();
                    writeFrame(out, candidateFrame(parts, GeminiInboundCodec.mapFinishReason(me.finishReason()), latestUsage));
                    if (!altSse) out.appendString(arrayOpened ? "]" : "[]");
                }
            }
            return out;
        }

        private void writeFrame(Buffer out, JsonObject frame) {
            if (altSse) {
                out.appendString("data: ").appendBuffer(frame.toBuffer()).appendString("\n\n");
            } else {
                out.appendString(arrayOpened ? "," : "[");
                arrayOpened = true;
                out.appendBuffer(frame.toBuffer());
            }
        }

        private static JsonObject candidateFrame(JsonArray parts, String finishReason, CanonicalUsage usage) {
            var candidate = new JsonObject().put("index", 0)
                    .put("content", new JsonObject().put("role", "model").put("parts", parts));
            if (finishReason != null) candidate.put("finishReason", finishReason);
            var frame = new JsonObject().put("candidates", new JsonArray().add(candidate));
            if (usage != null) frame.put("usageMetadata", GeminiInboundCodec.encodeUsage(usage));
            return frame;
        }
    }
}
