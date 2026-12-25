package io.adminplatform.extension.gateway;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.async.ByteArrayFeeder;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static io.adminplatform.extension.gateway.GwCanonicalIr.CanonicalUsage;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol;
import static io.adminplatform.extension.gateway.GwUsageNormalizer.*;
import static io.adminplatform.extension.gateway.GwPricingCalculator.Usage;

final class GwUsageParser {
    private static final int MAX_SSE_FRAME = 1024 * 1024;
    private static final JsonFactory JSON = new JsonFactory();
    private final Protocol protocol;
    private final boolean sse;
    private final boolean imageResponse;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final StringBuilder frame = new StringBuilder();
    private final JsonObject fields = new JsonObject();
    private String usageDetails;
    private final JsonParser json;
    private int depth;
    private int usageDepth;
    private int imagesDepth;
    private boolean topLevelArray;
    private boolean hasImages;
    private boolean skipFrame;
    private String eventName;
    private boolean afterCr;
    private boolean invalidJson;
    private boolean doneMarker, completed, streamFailed, arrayClosed;
    private int candidatesDepth;
    private long images;
    private CanonicalUsage usage;

    String streamError(boolean responses) {
        if (streamFailed) return "STREAM_ERROR";
        if (invalidJson) return "STREAM_INCOMPLETE";
        if (!sse && protocol == Protocol.GEMINI) return topLevelArray && arrayClosed && completed ? null : "STREAM_INCOMPLETE";
        boolean ended = protocol == Protocol.OPENAI && !responses ? doneMarker : completed;
        return ended ? null : "STREAM_INCOMPLETE";
    }

    private void observe(String event, JsonObject payload) {
        if ("error".equals(event) || "response.failed".equals(event) || "response.incomplete".equals(event)
                || payload.getValue("error") != null) streamFailed = true;
        switch (protocol) {
            case OPENAI -> {
                if ("response.completed".equals(event)) completed = true;
            }
            case ANTHROPIC -> {
                if ("message_stop".equals(event)) completed = true;
            }
            case GEMINI -> {
                var candidates = payload.getJsonArray("candidates");
                if (candidates != null) for (int i = 0; i < candidates.size(); i++) {
                    String value = candidates.getJsonObject(i).getString("finishReason");
                    if (value != null && !value.isBlank() && !"FINISH_REASON_UNSPECIFIED".equals(value)) completed = true;
                }
                if (payload.getValue("promptFeedback") instanceof JsonObject feedback
                        && feedback.getValue("blockReason") != null) streamFailed = true;
            }
        }
    }

    GwUsageParser(Protocol protocol, boolean sse, boolean imageResponse) {
        this.protocol = protocol;
        this.sse = sse;
        this.imageResponse = imageResponse;
        try {
            json = sse ? null : JSON.createNonBlockingByteArrayParser();
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    Usage usage() { return usage == null ? null : usage.toPricingUsage(); }
    Long images() { return hasImages ? images : null; }

    void accept(Buffer chunk) {
        if (sse) {
            for (byte value : chunk.getBytes()) {
                if (value == '\r' || value == '\n') {
                    if (value == '\r' || !afterCr) finishLine();
                    afterCr = value == '\r';
                } else {
                    afterCr = false;
                    if (line.size() < MAX_SSE_FRAME) line.write(value);
                    else skipFrame = true;
                }
            }
        } else if (!invalidJson) {
            byte[] bytes = chunk.getBytes();
            try {
                ((ByteArrayFeeder) json.getNonBlockingInputFeeder()).feedInput(bytes, 0, bytes.length);
                readJson();
            } catch (IOException | RuntimeException failure) {
                invalidJson = true;
                closeJson();
            }
        }
    }

    void finish() {
        if (sse) {
            if (line.size() > 0) finishLine();
            finishFrame();
        } else if (!invalidJson) {
            try {
                json.getNonBlockingInputFeeder().endOfInput();
                readJson();
            } catch (IOException | RuntimeException ignored) {
                invalidJson = true; // Keep any already parsed usage for partial billing.
            } finally {
                closeJson();
            }
        }
    }

    private void closeJson() {
        try {
            json.close();
        } catch (IOException ignored) {
            // The parser owns no network stream.
        }
    }

    private void finishLine() {
        if (line.size() == 0) {
            finishFrame();
        } else if (!skipFrame) {
            String value = line.toString(StandardCharsets.UTF_8);
            if (value.startsWith("event:")) {
                eventName = value.substring(value.startsWith("event: ") ? 7 : 6);
            } else if (value.startsWith("data:")) {
                if (frame.length() > 0) frame.append('\n');
                frame.append(value.substring(value.startsWith("data: ") ? 6 : 5));
                if (frame.length() > MAX_SSE_FRAME) {
                    frame.setLength(0);
                    skipFrame = true;
                }
            }
        }
        line.reset();
    }

    private void finishFrame() {
        if (skipFrame) invalidJson = true;
        if ("error".equals(eventName) || "response.failed".equals(eventName) || "response.incomplete".equals(eventName)) streamFailed = true;
        if (!skipFrame && "[DONE]".contentEquals(frame)) doneMarker = true;
        else if (!skipFrame && frame.length() > 0) {
            try {
                JsonObject payload = new JsonObject(frame.toString());
                String event = payload.getString("type", eventName);
                observe(event, payload);
                var values = switch (protocol) {
                    case GEMINI -> payload.getJsonObject("usageMetadata");
                    case ANTHROPIC -> "message_start".equals(event)
                            ? payload.getJsonObject("message", new JsonObject()).getJsonObject("usage")
                            : "message_delta".equals(event) ? payload.getJsonObject("usage") : null;
                    case OPENAI -> {
                        JsonObject usageObj = payload.getJsonObject("usage");
                        if (usageObj == null && payload.getValue("response") instanceof JsonObject resp) {
                            usageObj = resp.getJsonObject("usage");
                        }
                        yield usageObj;
                    }
                };
                updateUsage(values, "message_delta".equals(event));
            } catch (RuntimeException ignored) {
                invalidJson = true; // Still forward the original frame.
            }
        }
        frame.setLength(0);
        eventName = null;
        skipFrame = false;
    }

    private void readJson() throws IOException {
        JsonToken token;
        while ((token = json.nextToken()) != null && token != JsonToken.NOT_AVAILABLE) {
            switch (token) {
                case START_OBJECT, START_ARRAY -> {
                    if (protocol == Protocol.GEMINI && depth == 2 && topLevelArray) {
                        if ("candidates".equals(json.currentName()) && token == JsonToken.START_ARRAY) candidatesDepth = depth + 1;
                        if ("error".equals(json.currentName())) streamFailed = true;
                    }
                    if (depth == 0) topLevelArray = token == JsonToken.START_ARRAY;
                    if (imagesDepth != 0 && depth == imagesDepth && token == JsonToken.START_OBJECT) images++;
                    String name = json.currentName();
                    if (depth == (topLevelArray ? 2 : 1)) {
                        if (token == JsonToken.START_OBJECT && (protocol == Protocol.GEMINI ? "usageMetadata" : "usage").equals(name)) {
                            fields.clear();
                            usageDepth = depth + 1;
                        }
                        if (imageResponse && token == JsonToken.START_ARRAY && "data".equals(name)) {
                            imagesDepth = depth + 1;
                        }
                    }
                    if (protocol == Protocol.OPENAI && usageDepth != 0 && depth == usageDepth
                            && token == JsonToken.START_OBJECT
                            && (PROMPT_DETAILS.equals(name) || COMPLETION_DETAILS.equals(name)
                            || INPUT_DETAILS.equals(name) || OUTPUT_DETAILS.equals(name))) {
                        usageDetails = name;
                    }
                    depth++;
                }
                case END_OBJECT, END_ARRAY -> {
                    if (depth == 1 && token == JsonToken.END_ARRAY) arrayClosed = true;
                    if (depth == candidatesDepth) candidatesDepth = 0;
                    if (usageDetails != null && depth == usageDepth + 1) usageDetails = null;
                    if (usageDepth != 0 && usageDepth == depth) {
                        updateUsage(fields, false);
                        usageDepth = 0;
                    }
                    if (imagesDepth != 0 && imagesDepth == depth) {
                        hasImages = true;
                        imagesDepth = 0;
                    }
                    depth--;
                }
                case VALUE_STRING -> {
                    if (candidatesDepth != 0 && depth == candidatesDepth + 1 && "finishReason".equals(json.currentName())
                            && !json.getText().isBlank() && !"FINISH_REASON_UNSPECIFIED".equals(json.getText())) completed = true;
                }
                case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> {
                    String name = json.currentName();
                    if (usageDepth != 0 && name != null) {
                        if (depth == usageDepth && COUNTERS.contains(name)) {
                            fields.put(name, json.getNumberValue());
                        } else if (depth == usageDepth + 1
                                && (((PROMPT_DETAILS.equals(usageDetails) || INPUT_DETAILS.equals(usageDetails))
                                && "cached_tokens".equals(name))
                                || ((COMPLETION_DETAILS.equals(usageDetails) || OUTPUT_DETAILS.equals(usageDetails))
                                && "reasoning_tokens".equals(name)))) {
                            var details = fields.getJsonObject(usageDetails, new JsonObject());
                            fields.put(usageDetails, details.put(name, json.getNumberValue()));
                        }
                    }
                }
                default -> {}
            }
        }
    }

    private void updateUsage(JsonObject values, boolean anthropicDelta) {
        CanonicalUsage previous = anthropicDelta && usage != null ? usage : CanonicalUsage.ZERO;
        CanonicalUsage normalized = GwUsageNormalizer.decode(protocol, values, previous);
        if (normalized != null) usage = normalized;
    }
}
