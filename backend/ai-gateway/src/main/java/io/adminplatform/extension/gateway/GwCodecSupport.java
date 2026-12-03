package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.List;

import static io.adminplatform.extension.gateway.GwCanonicalIr.*;

final class GwCodecSupport {
    private GwCodecSupport() {}

    static ImagePart parseImageUrl(String url) {
        if (url == null || url.isBlank()) {
            throw new GwProtocolException(400, "INVALID_IMAGE", "Image url must not be blank");
        }
        if (url.startsWith("data:")) {
            int comma = url.indexOf(',');
            if (comma <= 5) {
                throw new GwProtocolException(400, "UNSUPPORTED_IMAGE_FORMAT", "Malformed data URI image");
            }
            String meta = url.substring(5, comma);
            if (!meta.endsWith(";base64")) {
                throw new GwProtocolException(400, "UNSUPPORTED_IMAGE_FORMAT", "Only base64 data URI images are supported");
            }
            String mimeType = meta.substring(0, meta.length() - 7);
            if (mimeType.isBlank()) {
                throw new GwProtocolException(400, "UNSUPPORTED_IMAGE_FORMAT", "Missing MIME type in data URI image");
            }
            String data = url.substring(comma + 1);
            if (data.isBlank()) {
                throw new GwProtocolException(400, "UNSUPPORTED_IMAGE_FORMAT", "Empty base64 payload in data URI image");
            }
            return new ImagePart(mimeType, data, null);
        }
        if (url.startsWith("http://") || url.startsWith("https://")) {
            return new ImagePart(null, null, url);
        }
        throw new GwProtocolException(400, "UNSUPPORTED_IMAGE_FORMAT", "Unsupported image URL format");
    }

    static String requireBase64(ImagePart image) {
        if (image.base64Data() == null || image.base64Data().isBlank() || image.mimeType() == null || image.mimeType().isBlank()) {
            throw new GwProtocolException(400, "UNSUPPORTED_IMAGE_FORMAT",
                    "Cross-protocol image requires base64 data URI (data:<mime>;base64,<data>)");
        }
        return image.base64Data();
    }

    static JsonObject parseJsonObject(String json) {
        if (json == null || json.isBlank()) return new JsonObject();
        try {
            return new JsonObject(json);
        } catch (RuntimeException ignored) {
            return new JsonObject();
        }
    }

    static String extractText(Object content) {
        if (content instanceof String text) return text;
        if (content instanceof JsonArray array) {
            var sb = new StringBuilder();
            for (Object item : array) {
                if (item instanceof JsonObject obj && "text".equals(obj.getString("type"))) {
                    String text = obj.getString("text");
                    if (text != null) sb.append(text);
                } else if (item instanceof String text) {
                    sb.append(text);
                }
            }
            return sb.toString();
        }
        if (content instanceof JsonObject obj) return obj.encode();
        return content == null ? "" : content.toString();
    }

    static List<String> stringList(Object value) {
        if (value instanceof String s) return s.isEmpty() ? List.of() : List.of(s);
        if (value instanceof JsonArray array) {
            var list = new ArrayList<String>(array.size());
            for (Object item : array) {
                if (item instanceof String s) list.add(s);
            }
            return List.copyOf(list);
        }
        return List.of();
    }

    static String joinTextParts(List<ContentPart> parts) {
        var sb = new StringBuilder();
        for (ContentPart part : parts) {
            if (part instanceof TextPart tp && tp.text() != null) sb.append(tp.text());
        }
        return sb.toString();
    }

    static String joinThinkingParts(List<ContentPart> parts) {
        var sb = new StringBuilder();
        for (ContentPart part : parts) {
            if (part instanceof ThinkingPart tp && tp.text() != null) sb.append(tp.text());
        }
        return sb.toString();
    }

    static Integer intOrNull(JsonObject obj, String key) {
        return obj.getValue(key) instanceof Number n ? n.intValue() : null;
    }

    static Double doubleOrNull(JsonObject obj, String key) {
        return obj.getValue(key) instanceof Number n ? n.doubleValue() : null;
    }

    static long longOrZero(JsonObject obj, String key) {
        return obj != null && obj.getValue(key) instanceof Number n ? n.longValue() : 0L;
    }
}
