package io.adminplatform.extension.gateway;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.BiConsumer;

final class SseFrameParser {
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final StringBuilder data = new StringBuilder();
    private final BiConsumer<String, String> onFrame;
    private String eventName;
    private boolean afterCr;

    SseFrameParser(BiConsumer<String, String> onFrame) {
        this.onFrame = onFrame;
    }

    void accept(Buffer chunk) {
        for (byte value : chunk.getBytes()) {
            if (value == '\r' || value == '\n') {
                if (value == '\r' || !afterCr) finishLine();
                afterCr = value == '\r';
            } else {
                afterCr = false;
                line.write(value);
            }
        }
    }

    void finish() {
        if (line.size() > 0) finishLine();
        finishFrame();
    }

    private void finishLine() {
        if (line.size() == 0) {
            finishFrame();
        } else {
            String value = line.toString(StandardCharsets.UTF_8);
            if (value.startsWith("event:")) {
                eventName = value.substring(value.startsWith("event: ") ? 7 : 6).strip();
            } else if (value.startsWith("data:")) {
                if (data.length() > 0) data.append('\n');
                data.append(value.substring(value.startsWith("data: ") ? 6 : 5));
            }
        }
        line.reset();
    }

    private void finishFrame() {
        if (data.length() > 0) {
            onFrame.accept(eventName, data.toString());
            data.setLength(0);
        }
        eventName = null;
    }

    static JsonObject parseJson(String raw) {
        return new JsonObject(raw);
    }
}
