package io.ledger.core.internal;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.vertx.core.json.JsonObject;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;

import static io.ledger.core.error.LedgerErrorCode.LEDGER_INVALID_ARGUMENT;
import static io.ledger.core.internal.LedgerSql.error;

final class PayloadHash {
    private static final ObjectMapper JSON = new ObjectMapper();

    private PayloadHash() {}

    static String hash(Object... fields) {
        try {
            byte[] encoded = JSON.writeValueAsBytes(normalize(JSON.valueToTree(fields)));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded));
        } catch (JacksonException | IllegalArgumentException cause) {
            throw error(LEDGER_INVALID_ARGUMENT, "Payload cannot be encoded as JSON");
        } catch (NoSuchAlgorithmException cause) {
            throw new IllegalStateException(cause);
        }
    }

    static Object metadata(JsonObject metadata) {
        return metadata == null ? null : metadata.getMap();
    }

    private static JsonNode normalize(JsonNode node) {
        if (node.isObject()) {
            var sorted = new TreeMap<String, JsonNode>();
            node.properties().forEach(field -> sorted.put(field.getKey(), normalize(field.getValue())));
            ObjectNode result = JSON.createObjectNode();
            return result.setAll(sorted);
        }
        if (node.isArray()) {
            var result = JSON.createArrayNode();
            node.forEach(item -> result.add(normalize(item)));
            return result;
        }
        return node;
    }
}
