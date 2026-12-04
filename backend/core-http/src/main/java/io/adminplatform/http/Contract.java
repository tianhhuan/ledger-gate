package io.adminplatform.http;

import io.adminplatform.api.ApiException;
import io.adminplatform.api.PageQuery;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class Contract {
    private static final Pattern PATH_VARIABLE = Pattern.compile("\\{([^}]+)}");
    private static final BigInteger MAX_ID = new BigInteger("18446744073709551615");
    private final JsonObject document;
    private final List<Operation> operations;

    public record Operation(HttpMethod method, String path, String id, String module, String permission, boolean publicRoute,
                            boolean stream, boolean extension, int success, boolean noStore, String mediaType, boolean bodyRequired, String schema,
                            List<JsonObject> parameters) {
        public String route() { return PATH_VARIABLE.matcher(path).replaceAll(":$1"); }
        public boolean audit() { return !module.equals("health") && !method.equals(HttpMethod.GET); }
    }

    public Contract() {
        try (var input = Contract.class.getResourceAsStream("/contract.json")) {
            if (input == null) throw new IllegalStateException("Missing HTTP contract resource");
            document = new JsonObject(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot load HTTP contract", failure);
        }
        var parsed = new ArrayList<Operation>();
        document.getJsonObject("paths").forEach(path -> ((JsonObject) path.getValue()).forEach(method -> {
            var definition = (JsonObject) method.getValue();
            var auth = definition.getJsonArray("security");
            var responses = definition.getJsonObject("responses");
            String success = responses.fieldNames().stream().filter(status -> status.matches("2[0-9]{2}"))
                    .findFirst().orElseThrow();
            var request = definition.getJsonObject("requestBody");
            var media = request == null ? null : request.getJsonObject("content");
            String mediaType = media == null ? null : media.fieldNames().iterator().next();
            var parameters = definition.getJsonArray("parameters", new JsonArray()).stream()
                    .map(JsonObject.class::cast).map(this::resolve).toList();
            String[] parts = path.getKey().split("/");
            String module = parts.length > 3 ? parts[3] : "health";
            boolean stream = auth != null && auth.stream().map(JsonObject.class::cast)
                    .anyMatch(scheme -> scheme.containsKey("sseTicket") || scheme.containsKey("gwMonitorTicket"));
            parsed.add(new Operation(HttpMethod.valueOf(method.getKey().toUpperCase(Locale.ROOT)), path.getKey(),
                    definition.getString("operationId"), module, definition.getString("x-permission"),
                    auth != null && auth.isEmpty(), stream, definition.getBoolean("x-extension", false),
                    Integer.parseInt(success), responses.getJsonObject(success).getJsonObject("headers", new JsonObject())
                            .containsKey("Cache-Control"), mediaType,
                    request != null && request.getBoolean("required", false),
                    media == null ? null : media.getJsonObject(mediaType).getJsonObject("schema").getString("$ref"), parameters));
        }));
        operations = List.copyOf(parsed);
    }

    public List<Operation> operations() { return operations; }
    public JsonObject specification() { return document.copy(); }

    Map<String, Object> parameters(Operation operation, RoutingContext ctx) {
        var values = new LinkedHashMap<String, Object>();
        for (JsonObject parameter : operation.parameters()) {
            String name = parameter.getString("name");
            boolean path = parameter.getString("in").equals("path");
            List<String> query = path ? List.of() : ctx.queryParam(name);
            if (query.size() > 1) throw ApiException.invalid(name, "Parameter must occur once");
            String value = path ? ctx.pathParam(name) : (query.isEmpty() ? null : query.getFirst());
            JsonObject schema = resolve(parameter.getJsonObject("schema"));
            if (value == null) {
                if (parameter.getBoolean("required", false)) throw ApiException.invalid(name, "Parameter is required");
                if (schema.containsKey("default")) values.put(name, schema.getValue("default"));
                continue;
            }
            Object typed;
            try {
                typed = switch (schema.getString("type")) {
                    case "integer" -> {
                        if (!value.matches("[0-9]+")) throw new IllegalArgumentException();
                        // Offset arithmetic saturates for arbitrarily large valid page numbers.
                        yield new BigInteger(value).min(BigInteger.valueOf(Long.MAX_VALUE)).longValueExact();
                    }
                    case "boolean" -> {
                        if (!value.equals("true") && !value.equals("false")) throw new IllegalArgumentException();
                        yield Boolean.valueOf(value);
                    }
                    default -> value;
                };
            } catch (IllegalArgumentException invalid) {
                throw ApiException.invalid(name, "Invalid parameter type");
            }
            check(parameter.getJsonObject("schema"), typed, name);
            values.put(name, typed);
        }
        return values;
    }

    static PageQuery page(Map<String, Object> params) {
        return new PageQuery(((Number) params.getOrDefault("page", 1)).longValue(),
                ((Number) params.getOrDefault("pageSize", 20)).intValue(),
                (String) params.get("keyword"), (String) params.get("sort"), params);
    }

    void validate(Operation operation, JsonObject body) {
        try { check(ref(operation.schema()), body, "body"); }
        catch (ApiException invalid) {
            String field = invalid.field();
            if (field != null && operation.extension() && (field.matches("entries/[0-9]+/amount")
                    || extensionFieldViolation(operation.id(), field)))
                throw ApiException.unprocessable(field, invalid.getMessage());
            throw invalid;
        }
    }

    private static boolean extensionFieldViolation(String operation, String field) {
        return switch (operation) {
            case "createLedgerPostingRule", "updateLedgerPostingRule" -> field.equals("legs") || field.startsWith("legs/");
            case "previewLedgerPostingRule", "executeLedgerPostingRule" -> field.equals("amount");
            case "expireOverdueLedgerHolds" -> field.equals("limit");
            case "closeLedgerPeriod" -> field.equals("periodKey");
            default -> false;
        };
    }

    public void validateResponse(Operation operation, Object payload) {
        var response = document.getJsonObject("paths").getJsonObject(operation.path())
                .getJsonObject(operation.method().name().toLowerCase(Locale.ROOT))
                .getJsonObject("responses").getJsonObject(Integer.toString(operation.success()));
        var media = response.getJsonObject("content", new JsonObject()).getJsonObject("application/json");
        if (media != null) check(media.getJsonObject("schema"), payload, "response");
    }

    private JsonObject ref(String ref) { return resolve(new JsonObject().put("$ref", ref)); }

    private JsonObject resolve(JsonObject schema) {
        String reference = schema.getString("$ref");
        if (reference == null) return schema;
        var resolved = document;
        for (String segment : reference.substring(2).split("/")) resolved = resolved.getJsonObject(segment);
        return resolved;
    }

    private void check(JsonObject raw, Object value, String field) {
        JsonObject schema = resolve(raw);
        if (schema.containsKey("const") && !java.util.Objects.equals(schema.getValue("const"), value))
            throw ApiException.invalid(field, "Unexpected value");
        if (schema.containsKey("enum") && !schema.getJsonArray("enum").contains(value))
            throw ApiException.invalid(field, "Value is outside the allowed set");
        if (schema.containsKey("not") && matches(schema.getJsonObject("not"), value, field))
            throw ApiException.invalid(field, "Unexpected value");
        for (String combinator : List.of("anyOf", "oneOf", "allOf")) {
            JsonArray variants = schema.getJsonArray(combinator);
            if (variants == null) continue;
            long matching = variants.stream().map(JsonObject.class::cast).filter(item -> matches(item, value, field)).count();
            if (matching == 0 || combinator.equals("oneOf") && matching != 1 || combinator.equals("allOf") && matching != variants.size())
                throw ApiException.invalid(field, "Value does not match the allowed schema");
        }
        Object type = schema.getValue("type");
        if (type instanceof JsonArray types && types.stream().map(String.class::cast).noneMatch(t -> matchesType(t, value))
                || type instanceof String single && !matchesType(single, value))
            throw ApiException.invalid(field, "Expected " + type);
        if (value instanceof JsonObject object) checkObject(schema, object, field);
        if (value instanceof JsonArray array) {
            size(schema, array.size(), "Items", field);
            if (schema.getBoolean("uniqueItems", false) && new HashSet<>(array.getList()).size() != array.size())
                throw ApiException.invalid(field, "Items must be unique");
            if (schema.containsKey("items"))
                for (int index = 0; index < array.size(); index++) check(schema.getJsonObject("items"), array.getValue(index), field + "/" + index);
        }
        if (value instanceof String string) {
            size(schema, string.codePointCount(0, string.length()), "Length", field);
            String pattern = schema.getString("pattern");
            if (pattern != null && !Pattern.compile(pattern).matcher(string).find())
                throw ApiException.invalid(field, "Invalid format");
            if ("#/components/schemas/Id".equals(raw.getString("$ref"))) {
                if (!string.matches("[1-9][0-9]{0,19}") || new BigInteger(string).compareTo(MAX_ID) > 0) throw ApiException.invalid(field, "ID is outside the unsigned range");
            }
            String format = schema.getString("format", "");
            if (format.equals("email") && !string.matches("[^@\\s]+@[^@\\s]+"))
                throw ApiException.invalid(field, "Invalid email");
            if (format.equals("date-time")) {
                try { Instant.parse(string); }
                catch (java.time.DateTimeException failure) { throw ApiException.invalid(field, "Invalid UTC timestamp"); }
            }
            if (Set.of("password", "currentPassword", "newPassword").contains(field)
                    && string.getBytes(StandardCharsets.UTF_8).length > 72)
                throw ApiException.invalid(field, "Password exceeds 72 UTF-8 bytes");
        }
        if (value instanceof Number number) {
            var actual = new BigDecimal(number.toString());
            for (String key : List.of("minimum", "maximum")) {
                if (!schema.containsKey(key)) continue;
                int cmp = actual.compareTo(new BigDecimal(schema.getValue(key).toString()));
                if (key.equals("minimum") ? cmp < 0 : cmp > 0)
                    throw ApiException.invalid(field, "Number is outside the allowed range");
            }
        }
    }

    private static boolean matchesType(String type, Object value) {
        return switch (type) {
            case "object" -> value instanceof JsonObject;
            case "array" -> value instanceof JsonArray;
            case "string" -> value instanceof String;
            case "integer" -> value instanceof Number n && new BigDecimal(n.toString()).stripTrailingZeros().scale() <= 0;
            case "boolean" -> value instanceof Boolean;
            case "null" -> value == null;
            default -> true;
        };
    }

    private void checkObject(JsonObject schema, JsonObject object, String field) {
        size(schema, object.size(), "Properties", field);
        for (Object required : schema.getJsonArray("required", new JsonArray())) {
            if (!object.containsKey(required.toString())) throw ApiException.invalid(propertyPath(field, required.toString()), "Field is required");
        }
        schema.getJsonObject("dependentRequired", new JsonObject()).forEach(dependency -> {
            if (object.containsKey(dependency.getKey())) for (Object required : (JsonArray) dependency.getValue()) {
                if (!object.containsKey(required.toString())) throw ApiException.invalid(propertyPath(field, required.toString()), "Field is required");
            }
        });
        var properties = schema.getJsonObject("properties", new JsonObject());
        Object additional = schema.getValue("additionalProperties");
        object.forEach(entry -> {
            var property = properties.getJsonObject(entry.getKey());
            if (property != null) check(property, entry.getValue(), propertyPath(field, entry.getKey()));
            else if (additional instanceof JsonObject valueSchema)
                check(valueSchema, entry.getValue(), propertyPath(field, entry.getKey()));
            else if (Boolean.FALSE.equals(additional))
                throw ApiException.invalid(propertyPath(field, entry.getKey()), "Unknown field");
        });
    }

    private static String propertyPath(String parent, String property) {
        return parent.equals("body") ? property : parent + "/" + property;
    }

    private boolean matches(JsonObject schema, Object value, String field) {
        try { check(schema, value, field); return true; }
        catch (ApiException invalid) { return false; }
    }

    private static void size(JsonObject schema, int size, String suffix, String field) {
        if (size < schema.getInteger("min" + suffix, 0) || size > schema.getInteger("max" + suffix, Integer.MAX_VALUE))
            throw ApiException.invalid(field, "Size is outside the allowed range");
    }
}
