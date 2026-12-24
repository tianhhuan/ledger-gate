package io.adminplatform.extension.gateway;

import io.adminplatform.api.ApiException;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.codec.BodyCodec;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static io.adminplatform.extension.gateway.GwHttpSupport.*;

final class GwProviders {
    private static final Set<String> RESERVED_HEADERS = Set.of(
            "authorization", "x-api-key", "x-goog-api-key", "anthropic-version", "proxy-authorization",
            "proxy-authenticate", "cookie", "set-cookie", "connection", "keep-alive", "te", "trailer",
            "transfer-encoding", "upgrade", "proxy-connection", "host", "content-length");

    private static final String COUNTS = """
            (SELECT COUNT(*) FROM gw_provider_key k WHERE k.provider_id=p.id) AS key_count,
            (SELECT COUNT(*) FROM gw_provider_key k WHERE k.provider_id=p.id AND k.enabled=1) AS active_key_count
            """;
    private final Pool pool;
    private final WebClient web;
    private final GwCryptoService crypto;
    private final GwEpochService epochs;
    private final GwKeyCooldownTracker cooldowns;

    GwProviders(Pool pool, WebClient web, GwCryptoService crypto, GwEpochService epochs, GwKeyCooldownTracker cooldowns) {
        this.pool = pool;
        this.web = web;
        this.crypto = crypto;
        this.epochs = epochs;
        this.cooldowns = cooldowns;
    }

    Future<JsonObject> list(RoutingContext ctx) {
        var page = page(ctx);
        return new Filter().keyword("name LIKE ? ESCAPE '!'", page.keyword())
                .page(pool, page, "(SELECT p.*, " + COUNTS + " FROM gw_provider p) providers", "id", row -> Future.succeededFuture(view(row)));
    }

    Future<JsonObject> get(RoutingContext ctx) {
        return provider(pool, id(ctx), false).map(GwProviders::view);
    }

    Future<JsonObject> create(RoutingContext ctx) {
        JsonObject body = body(ctx);
        validate(body);
        String plaintext = body.getString("apiKey");
        if (plaintext.isBlank()) throw ApiException.invalid("apiKey", "Credential is required");
        var key = crypto.encrypt(plaintext);
        return pool.withTransaction(conn -> sql(conn, """
                INSERT INTO gw_provider (name,protocol,vendor,base_url,default_headers_json,inject_stream_usage,
                    charge_on_safety_block,timeout_ms,enabled,supports_responses_api,api_key_ciphertext,api_key_iv,api_key_key_version,
                    api_key_masked,created_by,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'********',?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, body.getString("name"), body.getString("protocol"), body.getString("vendor", "STANDARD"),
                body.getString("baseUrl"), body.getJsonObject("defaultHeaders"), body.getBoolean("injectStreamUsage"),
                body.getBoolean("chargeOnSafetyBlock"), body.getInteger("timeoutMs"), body.getBoolean("enabled"),
                body.getBoolean("supportsResponsesApi", true), key.ciphertext(), key.iv(), key.keyVersion(),
                id(actor(ctx).id(), "createdBy"))
                .compose(insert -> {
                    long providerId = insert.property(MySQLClient.LAST_INSERTED_ID);
                    return GwProviderKeys.insert(conn, providerId, "Default", key, 100, 10, true, null)
                            .compose(ignored -> provider(conn, providerId, false));
                }))
                .compose(row -> epochs.changed("provider:create").map(view(row)));
    }

    Future<JsonObject> update(RoutingContext ctx) {
        long id = id(ctx);
        JsonObject body = body(ctx);
        validate(body);
        String plaintext = body.getString("apiKey");
        var key = plaintext == null || plaintext.isBlank() ? null : crypto.encrypt(plaintext);
        return pool.withTransaction(conn -> provider(conn, id, true).compose(current -> {
            Future<Row> incompatible = body.getString("protocol").equals("ANTHROPIC")
                    ? first(conn, """
                        SELECT t.id FROM gw_route_target t JOIN gw_model_route r ON r.id=t.route_id
                        WHERE t.provider_id=? AND r.route_type<>'CHAT' LIMIT 1 FOR SHARE
                        """, id)
                    : Future.succeededFuture(null);
            return incompatible.compose(reference -> {
                if (reference != null) throw ApiException.conflict("Provider is used by a non-CHAT route");
                return sql(conn, """
                        UPDATE gw_provider SET name=?,protocol=?,vendor=?,base_url=?,default_headers_json=?,inject_stream_usage=?,
                            charge_on_safety_block=?,timeout_ms=?,enabled=?,supports_responses_api=?,api_key_ciphertext=?,api_key_iv=?,
                            api_key_key_version=?,api_key_masked=?,updated_at=UTC_TIMESTAMP(3) WHERE id=?
                        """, body.getString("name"), body.getString("protocol"),
                        body.getString("vendor", current.getString("vendor") == null ? "STANDARD" : current.getString("vendor")),
                        body.getString("baseUrl"),
                        body.getJsonObject("defaultHeaders"), body.getBoolean("injectStreamUsage"),
                        body.getBoolean("chargeOnSafetyBlock"), body.getInteger("timeoutMs"), body.getBoolean("enabled"),
                        body.getBoolean("supportsResponsesApi", current.getBoolean("supports_responses_api")),
                        key == null ? current.getString("api_key_ciphertext") : key.ciphertext(),
                        key == null ? current.getString("api_key_iv") : key.iv(),
                        key == null ? current.getInteger("api_key_key_version") : key.keyVersion(),
                        key == null ? current.getString("api_key_masked") : "********", id);
            }).compose(ignored -> key == null ? Future.<Long>succeededFuture() : GwProviderKeys.replaceDefault(conn, id, key))
                    .compose(keyId -> provider(conn, id, false).map(row -> new UpdatedProvider(row, keyId)));
        })).compose(updated -> {
            if (updated.keyId() != null) cooldowns.reset(updated.keyId());
            return epochs.changed("provider:update").map(view(updated.row()));
        });
    }

    private record UpdatedProvider(Row row, Long keyId) {}

    Future<Void> delete(RoutingContext ctx) {
        long id = id(ctx);
        String message = "Provider is referenced by a route target";
        return pool.withTransaction(conn -> provider(conn, id, true).compose(row ->
                first(conn, "SELECT id FROM gw_route_target WHERE provider_id=? LIMIT 1 FOR SHARE", id))
                .compose(reference -> {
                    if (reference != null) throw ApiException.conflict(message);
                    return deleted(sql(conn, "DELETE FROM gw_provider WHERE id=?", id));
                })).recover(error -> conflict(error, 1451, message))
                .compose(ignored -> epochs.changed("provider:delete").mapEmpty());
    }

    Future<JsonObject> test(RoutingContext ctx) {
        return provider(pool, id(ctx), false).compose(row ->
                probe(row.getString("protocol"), row.getString("base_url"), row.getInteger("timeout_ms"),
                        row.getJsonObject("default_headers_json"),
                        () -> crypto.decrypt(row.getString("api_key_ciphertext"), row.getString("api_key_iv"))));
    }

    Future<JsonArray> discoverModels(RoutingContext ctx) {
        long providerId = id(ctx.pathParam("providerId"), "providerId");
        List<String> keyParams = ctx.queryParam("providerKeyId");
        Long requestedKeyId = null;
        if (!keyParams.isEmpty() && !keyParams.getFirst().isBlank()) {
            requestedKeyId = id(keyParams.getFirst(), "providerKeyId");
        }
        return discoverModels(providerId, requestedKeyId);
    }

    Future<JsonArray> discoverModels(long providerId, Long requestedKeyId) {
        return provider(pool, providerId, false).compose(providerRow ->
                sql(pool, "SELECT * FROM gw_provider_key WHERE provider_id=? ORDER BY priority,id", providerId)
                        .compose(keyRows -> {
                            String credential = selectDiscoveryKey(providerRow, keyRows, requestedKeyId);
                            return discoverUpstream(
                                    providerRow.getString("protocol"),
                                    providerRow.getString("base_url"),
                                    providerRow.getInteger("timeout_ms"),
                                    providerRow.getJsonObject("default_headers_json"),
                                    () -> credential);
                        }));
    }

    private String selectDiscoveryKey(Row providerRow, io.vertx.sqlclient.RowSet<Row> keyRows, Long requestedKeyId) {
        List<Row> allKeys = new ArrayList<>();
        for (Row r : keyRows) allKeys.add(r);
        if (requestedKeyId != null) {
            Row matched = allKeys.stream()
                    .filter(r -> Long.valueOf(requestedKeyId).equals(r.getLong("id")))
                    .findFirst()
                    .orElseThrow(ApiException::missing);
            return crypto.decrypt(matched.getString("api_key_ciphertext"), matched.getString("api_key_iv"));
        }
        List<Row> enabled = allKeys.stream().filter(r -> Boolean.TRUE.equals(r.getBoolean("enabled"))).toList();
        if (!enabled.isEmpty()) {
            Row selected = enabled.stream()
                    .filter(r -> !cooldowns.isCoolingDown(r.getLong("id")))
                    .findFirst()
                    .orElse(enabled.getFirst());
            return crypto.decrypt(selected.getString("api_key_ciphertext"), selected.getString("api_key_iv"));
        }
        if (allKeys.isEmpty() && providerRow.getString("api_key_ciphertext") != null
                && !providerRow.getString("api_key_ciphertext").isEmpty()) {
            return crypto.decrypt(providerRow.getString("api_key_ciphertext"), providerRow.getString("api_key_iv"));
        }
        throw ApiException.unprocessable("providerKeyId", "VALIDATION_FAILED", "Provider has no enabled API key");
    }

    Future<JsonArray> discoverUpstream(String protocol, String url, int timeoutMs, JsonObject headers,
                                       java.util.function.Supplier<String> credential) {
        return Future.succeededFuture().compose(ignored -> {
            String key = credential.get();
            String base = baseUrl(url).toASCIIString().replaceFirst("/+$", "");
            String endpoint = base + (protocol.equals("GEMINI") ? "/v1beta/models" : "/v1/models");
            var request = web.getAbs(endpoint).followRedirects(false).timeout(timeoutMs).as(BodyCodec.buffer());
            validateHeaders(headers);
            GwSessionHeaders.applyStatic(headers, request.headers());
            switch (protocol) {
                case "OPENAI" -> request.putHeader("Authorization", "Bearer " + key);
                case "ANTHROPIC" -> request.putHeader("x-api-key", key).putHeader("anthropic-version", "2023-06-01");
                case "GEMINI" -> request.putHeader("x-goog-api-key", key);
                default -> throw new IllegalStateException("Unsupported provider protocol");
            }
            return request.send().recover(failure ->
                    Future.failedFuture(ApiException.unprocessable(null, "UPSTREAM_DISCOVERY_FAILED",
                            "Upstream model discovery failed")))
                    .map(response -> {
                        int status = response.statusCode();
                        if (status == 429) {
                            throw new ApiException(429, "UPSTREAM_RATE_LIMITED", "Upstream provider rate limited model discovery");
                        }
                        if (status < 200 || status >= 300) {
                            throw ApiException.unprocessable(null, "UPSTREAM_DISCOVERY_FAILED",
                                    "Upstream model discovery returned HTTP " + status);
                        }
                        JsonObject payload;
                        try {
                            payload = response.bodyAsJsonObject();
                            if (payload == null) throw new IllegalArgumentException();
                        } catch (RuntimeException invalid) {
                            throw ApiException.unprocessable(null, "UPSTREAM_DISCOVERY_FAILED",
                                    "Upstream returned malformed model list");
                        }
                        return parseDiscoveredModels(protocol, payload);
                    });
        });
    }

    static JsonArray parseDiscoveredModels(String protocol, JsonObject payload) {
        var result = new JsonArray();
        var seen = new LinkedHashSet<String>();
        if ("GEMINI".equals(protocol)) {
            JsonArray models = payload.getJsonArray("models", new JsonArray());
            for (Object item : models) {
                if (!(item instanceof JsonObject obj)) continue;
                String rawName = obj.getString("name");
                if (rawName == null || rawName.isBlank()) continue;
                String modelId = rawName.startsWith("models/") ? rawName.substring("models/".length()) : rawName;
                modelId = modelId.strip();
                if (modelId.isEmpty() || modelId.length() > 256 || !seen.add(modelId)) continue;
                var model = new JsonObject()
                        .put("upstreamModel", modelId)
                        .put("routeType", inferRouteType(modelId));
                String displayName = trimTo(obj.getString("displayName"), 256);
                if (displayName != null) model.put("displayName", displayName);
                String description = trimTo(obj.getString("description"), 512);
                if (description != null) model.put("description", description);
                Integer ctxWindow = positiveIntOrNull(obj.getValue("inputTokenLimit"));
                if (ctxWindow != null) model.put("contextWindow", ctxWindow);
                Integer maxOut = positiveIntOrNull(obj.getValue("outputTokenLimit"));
                if (maxOut != null) model.put("maxOutputTokens", maxOut);
                result.add(model);
            }
            return result;
        }
        JsonArray data = payload.getJsonArray("data", new JsonArray());
        for (Object item : data) {
            if (!(item instanceof JsonObject obj)) continue;
            String rawId = obj.getString("id");
            if (rawId == null || rawId.isBlank()) continue;
            String modelId = rawId.strip();
            if (modelId.length() > 256 || !seen.add(modelId)) continue;
            var model = new JsonObject()
                    .put("upstreamModel", modelId)
                    .put("routeType", inferRouteType(modelId));
            String displayName = trimTo(obj.getString("display_name", obj.getString("displayName")), 256);
            if (displayName != null) model.put("displayName", displayName);
            result.add(model);
        }
        return result;
    }

    static String inferRouteType(String upstreamModel) {
        String lower = upstreamModel.toLowerCase(Locale.ROOT);
        if (lower.contains("whisper") || lower.contains("transcribe") || lower.contains("stt")) return "AUDIO_STT";
        if (lower.contains("tts") || lower.contains("speech")) return "AUDIO_TTS";
        if (lower.contains("embed")) return "EMBEDDING";
        if (lower.contains("imagen") || lower.contains("dall-e") || lower.contains("image")) return "IMAGE";
        if (lower.contains("veo") || lower.contains("sora") || lower.contains("video")) return "VIDEO";
        return "CHAT";
    }

    private static String trimTo(String value, int maxLen) {
        if (value == null) return null;
        String s = value.strip();
        if (s.isEmpty()) return null;
        return s.length() > maxLen ? s.substring(0, maxLen) : s;
    }

    private static Integer positiveIntOrNull(Object value) {
        if (value instanceof Number n) {
            long v = n.longValue();
            if (v >= 1 && v <= Integer.MAX_VALUE) return (int) v;
        }
        return null;
    }

    Future<JsonObject> probe(String protocol, String url, int timeoutMs, JsonObject headers,
                             java.util.function.Supplier<String> credential) {
        long start = System.nanoTime();
        return Future.succeededFuture().compose(ignored -> {
            String key = credential.get();
            String base = baseUrl(url).toASCIIString().replaceFirst("/+$", "");
            String endpoint = base + (protocol.equals("GEMINI") ? "/v1beta/models" : "/v1/models");
            var request = web.getAbs(endpoint).followRedirects(false).timeout(timeoutMs).as(BodyCodec.none());
            validateHeaders(headers);
            GwSessionHeaders.applyStatic(headers, request.headers());
            switch (protocol) {
                case "OPENAI" -> request.putHeader("Authorization", "Bearer " + key);
                case "ANTHROPIC" -> request.putHeader("x-api-key", key).putHeader("anthropic-version", "2023-06-01");
                case "GEMINI" -> request.putHeader("x-goog-api-key", key);
                default -> throw new IllegalStateException("Unsupported provider protocol");
            }
            return request.send().map(response -> diagnostic(start, response.statusCode()));
        }).recover(failure -> Future.succeededFuture(diagnostic(start, null)));
    }

    private static JsonObject diagnostic(long start, Integer status) {
        boolean ok = status != null && status >= 200 && status < 300;
        return new JsonObject().put("ok", ok).put("httpStatus", status)
                .put("latencyMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
                .put("message", ok ? null : status == null ? "Upstream probe failed" : "Upstream returned an unsuccessful status");
    }

    static Future<Row> provider(SqlClient db, long id, boolean lock) {
        if (lock) return requireRow(db, "SELECT * FROM gw_provider WHERE id=? FOR UPDATE", id);
        return requireRow(db, "SELECT p.*, " + COUNTS + " FROM gw_provider p WHERE p.id=?", id);
    }

    private static void validate(JsonObject body) {
        String vendor = body.getString("vendor");
        if (vendor != null && !vendor.equals("STANDARD") && !vendor.equals("OPENROUTER"))
            throw ApiException.invalid("vendor", "Vendor must be STANDARD or OPENROUTER");
        baseUrl(body.getString("baseUrl"));
        validateHeaders(body.getJsonObject("defaultHeaders"));
        validateCredential(body.getString("apiKey"));
    }

    static void validateCredential(String key) {
        if (key != null && key.chars().anyMatch(c -> c < 32 || c == 127))
            throw ApiException.invalid("apiKey", "Credential contains an invalid header character");
    }

    private static URI baseUrl(String value) {
        try {
            URI uri = URI.create(value);
            if (("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null && uri.getPort() <= 65535) return uri;
        } catch (IllegalArgumentException ignored) {
            // Return the same diagnostic for all malformed URLs.
        }
        throw ApiException.invalid("baseUrl", "Expected an HTTP(S) base URL without credentials, query, or fragment");
    }

    private static void validateHeaders(JsonObject headers) {
        var names = new java.util.HashSet<String>();
        for (var header : headers) {
            String name = header.getKey().toLowerCase(Locale.ROOT);
            if (!name.matches("[!#$%&'*+.^_`|~0-9a-z-]+") || RESERVED_HEADERS.contains(name) || !names.add(name))
                throw ApiException.invalid("defaultHeaders", "Invalid, reserved, or duplicate header name");
            if (!(header.getValue() instanceof String value) || value.codePointCount(0, value.length()) > 4096
                    || value.chars().anyMatch(c -> (c < 32 && c != '\t') || c == 127))
                throw ApiException.invalid("defaultHeaders", "Invalid header value");
            if (value.startsWith("{session.") && !GwSessionHeaders.dynamic(value))
                throw ApiException.invalid("defaultHeaders", "Expected {session.id} or {session.id!}");
        }
    }

    private static JsonObject view(Row row) {
        String masked = row.getString("api_key_masked");
        boolean hasKey = !row.getString("api_key_ciphertext").isEmpty();
        return timestamps(row, new JsonObject().put("id", Long.toString(row.getLong("id")))
                .put("name", row.getString("name")).put("protocol", row.getString("protocol"))
                .put("vendor", row.getString("vendor") == null ? "STANDARD" : row.getString("vendor"))
                .put("supportsResponsesApi", row.getBoolean("supports_responses_api"))
                .put("keyCount", row.getLong("key_count")).put("activeKeyCount", row.getLong("active_key_count"))
                .put("baseUrl", row.getString("base_url")).put("injectStreamUsage", row.getBoolean("inject_stream_usage"))
                .put("chargeOnSafetyBlock", row.getBoolean("charge_on_safety_block")).put("timeoutMs", row.getInteger("timeout_ms"))
                .put("defaultHeaders", row.getJsonObject("default_headers_json")).put("enabled", row.getBoolean("enabled"))
                .put("apiKeyMasked", hasKey && masked != null && !masked.isEmpty() ? "********" : null).put("hasApiKey", hasKey));
    }
}
