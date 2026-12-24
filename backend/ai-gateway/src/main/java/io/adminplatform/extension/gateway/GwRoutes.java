package io.adminplatform.extension.gateway;

import io.adminplatform.api.ApiException;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.adminplatform.extension.gateway.GwHttpSupport.*;

final class GwRoutes {
    private static final List<String> PRICES = List.of("inputPriceNanoUsdPerMillionTokens", "outputPriceNanoUsdPerMillionTokens",
            "reasoningPriceNanoUsdPerMillionTokens", "cacheReadPriceNanoUsdPerMillionTokens", "cacheWritePriceNanoUsdPerMillionTokens");
    private static final List<String> PRICE_COLUMNS = List.of("input_price_nano_usd", "output_price_nano_usd", "reasoning_price_nano_usd",
            "cache_read_price_nano_usd", "cache_write_price_nano_usd");
    private static final String FIELDS = """
            model_code=?,display_name=?,route_type=?,pricing_mode=?,default_max_tokens=?,input_price_nano_usd=?,
            output_price_nano_usd=?,reasoning_price_nano_usd=?,cache_read_price_nano_usd=?,cache_write_price_nano_usd=?,
            pricing_config_json=?,enabled=?,routing_strategy=?,sticky_ttl_sec=?,description=?,capabilities_json=?,
            context_window=?,max_output_tokens=?,catalog_visible=?,updated_at=UTC_TIMESTAMP(3)
            """;

    private final Pool pool;
    private final GwEpochService epochs;

    GwRoutes(Pool pool, GwEpochService epochs) {
        this.pool = pool;
        this.epochs = epochs;
    }

    Future<JsonObject> list(RoutingContext ctx) {
        var page = page(ctx);
        var filter = new Filter().keyword("(model_code LIKE ? ESCAPE '!' OR display_name LIKE ? ESCAPE '!')", page.keyword());
        if (page.filter("routeType") != null) filter.where("route_type=?", page.filter("routeType"));
        return pool.withTransaction(conn -> filter.page(conn, page, "gw_model_route", "id", row -> view(conn, row)));
    }

    Future<JsonObject> get(RoutingContext ctx) {
        return pool.withTransaction(conn -> route(conn, id(ctx), false).compose(row -> view(conn, row)));
    }

    Future<JsonObject> create(RoutingContext ctx) {
        return write(body(ctx), null);
    }

    Future<JsonObject> update(RoutingContext ctx) {
        return write(body(ctx), id(ctx));
    }

    private Future<JsonObject> write(JsonObject body, Long routeId) {
        List<Object> fields = validate(body);
        JsonArray targets = body.getJsonArray("targets");
        boolean token = body.getString("pricingMode").equals("TOKEN");
        return pool.withTransaction(conn -> validateTargets(conn, targets, body.getString("routeType"), token)
                .compose(ignored -> saveRoute(conn, routeId, fields))
                .compose(id -> saveTargets(conn, id, targets, token)
                        .compose(ignored -> route(conn, id, false))
                        .compose(row -> view(conn, row))))
                .recover(error -> conflict(error, 1062, "modelCode already exists"))
                .compose(result -> epochs.changed(routeId == null ? "route:create" : "route:update").map(result));
    }

    private Future<Long> saveRoute(SqlClient conn, Long routeId, List<Object> fields) {
        if (routeId == null) return sql(conn, "INSERT INTO gw_model_route SET " + FIELDS + ",created_at=UTC_TIMESTAMP(3)",
                fields.toArray()).map(rows -> rows.property(MySQLClient.LAST_INSERTED_ID));
        return route(conn, routeId, true).compose(row -> {
            Future<Void> guard = row.getString("model_code").equals(fields.getFirst()) ? Future.succeededFuture() : checkReferences(conn, row);
            fields.add(routeId);
            return guard.compose(ignored -> sql(conn, "UPDATE gw_model_route SET " + FIELDS + " WHERE id=?", fields.toArray()))
                    .map(routeId);
        });
    }

    Future<Void> delete(RoutingContext ctx) {
        long id = id(ctx);
        return pool.withTransaction(conn -> route(conn, id, true).compose(row -> checkReferences(conn, row))
                .compose(ignored -> deleted(sql(conn, "DELETE FROM gw_model_route WHERE id=?", id))))
                .compose(ignored -> epochs.changed("route:delete").mapEmpty());
    }

    private static Future<Void> checkReferences(SqlClient conn, Row row) {
        return first(conn, """
                SELECT id FROM gw_virtual_key WHERE JSON_CONTAINS(allowed_models_json, JSON_QUOTE(?))
                LIMIT 1 FOR SHARE
                """, row.getString("model_code")).compose(key -> {
            if (key != null) throw ApiException.conflict("Route is referenced by a virtual key");
            return first(conn, """
                    SELECT id FROM gw_media_job WHERE route_id=? AND status IN ('QUEUED','RUNNING') LIMIT 1 FOR SHARE
                    """, row.getLong("id"));
        }).map(job -> {
            if (job != null) throw ApiException.conflict("Route is referenced by an active media job");
            return null;
        });
    }

    private static Future<Row> route(SqlClient conn, long id, boolean lock) {
        return requireRow(conn, "SELECT * FROM gw_model_route WHERE id=?" + (lock ? " FOR UPDATE" : ""), id);
    }

    private static List<Object> validate(JsonObject body) {
        String type = body.getString("routeType");
        String mode = body.getString("pricingMode");
        Set<String> modes = switch (type) {
            case "CHAT", "EMBEDDING" -> Set.of("TOKEN");
            case "IMAGE" -> Set.of("PER_IMAGE", "PER_JOB");
            case "VIDEO" -> Set.of("PER_VIDEO_SECOND", "PER_JOB");
            case "AUDIO_STT" -> Set.of("PER_AUDIO_SECOND");
            case "AUDIO_TTS" -> Set.of("PER_1K_CHARS");
            default -> throw ApiException.invalid("routeType", "Unsupported route type");
        };
        if (!modes.contains(mode)) throw ApiException.invalid("pricingMode", "Pricing mode does not match routeType");
        Integer maxTokens = body.getInteger("defaultMaxTokens");
        if (!type.equals("CHAT") && maxTokens != null)
            throw ApiException.invalid("defaultMaxTokens", "Only CHAT supports defaultMaxTokens");

        var fields = new ArrayList<>();
        fields.add(body.getString("modelCode"));
        fields.add(body.getString("displayName"));
        fields.add(type);
        fields.add(mode);
        fields.add(maxTokens);
        boolean token = mode.equals("TOKEN");
        for (String price : PRICES) {
            Long value = amount(body, price);
            if (token && value == null) throw ApiException.invalid(price, "Token price is required");
            if (!token && value != null) throw ApiException.invalid(price, "Token price requires TOKEN pricing");
            fields.add(value == null ? 0L : value);
        }
        JsonObject pricing = body.getJsonObject("pricingConfigJson");
        if (token == (pricing != null))
            throw ApiException.invalid("pricingConfigJson", token ? "TOKEN pricing uses token prices" : "Media pricing requires a configuration");
        validatePricing(pricing, "pricingConfigJson/");
        JsonObject tier = body.getJsonObject("tieredPricing");
        validateTier(tier, "tieredPricing", token);
        fields.add(tier == null ? pricing : new JsonObject().put("tieredPricing", tier));
        fields.add(body.getBoolean("enabled"));
        fields.add(body.getString("routingStrategy", "PRIORITY_WEIGHT"));
        fields.add(body.getInteger("stickyTtlSec", 0));
        fields.add(body.getString("description"));
        fields.add(body.getJsonObject("capabilities"));
        fields.add(body.getInteger("contextWindow"));
        fields.add(body.getInteger("maxOutputTokens"));
        fields.add(body.getBoolean("catalogVisible", true));
        return fields;
    }

    private static void validatePricing(JsonObject pricing, String path) {
        if (pricing == null) return;
        amount(pricing, "unitPriceNanoUsd", path + "unitPriceNanoUsd");
        var codes = new HashSet<String>();
        JsonArray specs = pricing.getJsonArray("specMultipliers");
        for (int i = 0; i < specs.size(); i++) {
            JsonObject spec = specs.getJsonObject(i);
            String field = path + "specMultipliers/" + i + "/";
            if (!codes.add(spec.getString("specCode"))) throw ApiException.invalid(field + "specCode", "Specification code must be unique");
            if (new BigDecimal(spec.getString("multiplier")).signum() <= 0)
                throw ApiException.invalid(field + "multiplier", "Multiplier must be positive");
        }
    }

    private static void validateTier(JsonObject tier, String path, boolean token) {
        if (tier == null) return;
        if (!token) throw ApiException.invalid(path, "Tiered pricing requires TOKEN pricing");
        Integer threshold = tier.getInteger("longContextThresholdTokens");
        if (threshold == null || threshold <= 0)
            throw ApiException.invalid(path + "/longContextThresholdTokens", "Threshold must be positive");
        for (String price : List.of("input", "output", "reasoning", "cacheRead", "cacheWrite")) {
            String field = price + "PriceNanoUsd";
            amount(tier, field, path + "/" + field);
        }
    }

    private record TargetIdentity(long providerId, String upstreamModel) {}

    private static Future<Void> validateTargets(SqlClient conn, JsonArray targets, String type, boolean token) {
        var distinct = new HashSet<TargetIdentity>();
        var providerIds = new java.util.TreeSet<Long>();
        for (int i = 0; i < targets.size(); i++) {
            JsonObject target = targets.getJsonObject(i);
            String path = "targets/" + i + "/";
            long providerId = id(target.getString("providerId"), path + "providerId");
            providerIds.add(providerId);
            if (!distinct.add(new TargetIdentity(providerId, target.getString("upstreamModel"))))
                throw ApiException.invalid(path + "upstreamModel", "Provider and upstream model pair must be unique");
            JsonObject override = target.getJsonObject("upstreamPricingOverride");
            if (override != null) {
                String pricingPath = path + "upstreamPricingOverride/";
                for (String price : PRICES) {
                    Long value = amount(override, price, pricingPath + price);
                    if (!token && value != null) throw ApiException.invalid(pricingPath + price, "Token price requires TOKEN pricing");
                }
                JsonObject pricing = override.getJsonObject("pricingConfigJson");
                if (token && pricing != null)
                    throw ApiException.invalid(pricingPath + "pricingConfigJson", "TOKEN pricing uses token prices");
                validatePricing(pricing, pricingPath + "pricingConfigJson/");
                validateTier(override.getJsonObject("tieredPricing"), pricingPath + "tieredPricing", token);
            }
            validateUpstreamParams(target.getValue("upstreamParams"), path + "upstreamParams");
        }
        String marks = String.join(",", java.util.Collections.nCopies(providerIds.size(), "?"));
        return sql(conn, "SELECT id,protocol FROM gw_provider WHERE id IN (" + marks + ") ORDER BY id FOR SHARE",
                providerIds.toArray()).map(rows -> {
            var protocols = new java.util.HashMap<Long, String>();
            for (Row row : rows) protocols.put(row.getLong("id"), row.getString("protocol"));
            for (int i = 0; i < targets.size(); i++) {
                String field = "targets/" + i + "/providerId";
                String protocol = protocols.get(id(targets.getJsonObject(i).getString("providerId"), field));
                if (protocol == null) throw ApiException.invalid(field, "Provider does not exist");
                if (!type.equals("CHAT") && protocol.equals("ANTHROPIC"))
                    throw ApiException.unprocessable(field, "VALIDATION_FAILED", "ANTHROPIC targets only support CHAT");
            }
            return null;
        });
    }

    private static Future<Void> saveTargets(SqlClient conn, long routeId, JsonArray targets, boolean token) {
        return sql(conn, "SELECT * FROM gw_route_target WHERE route_id=? ORDER BY id FOR UPDATE", routeId)
                .compose(rows -> {
                    var existing = new java.util.HashMap<TargetIdentity, Row>();
                    var remove = new ArrayList<Tuple>();
                    for (Row row : rows) {
                        var identity = new TargetIdentity(row.getLong("provider_id"), row.getString("upstream_model"));
                        if (existing.putIfAbsent(identity, row) != null) remove.add(Tuple.of(row.getLong("id")));
                    }
                    var insert = new ArrayList<Tuple>();
                    var update = new ArrayList<Tuple>();
                    for (Object item : targets) {
                        JsonObject target = (JsonObject) item;
                        long providerId = id(target.getString("providerId"), "providerId");
                        String model = target.getString("upstreamModel");
                        Row old = existing.remove(new TargetIdentity(providerId, model));
                        JsonObject override = target.getJsonObject("upstreamPricingOverride");
                        int weight = target.getInteger("weight");
                        int priority = target.getInteger("priority");
                        boolean enabled = target.getBoolean("enabled");
                        if (old != null && token && (override == null || !override.containsKey("tieredPricing"))) {
                            var prior = old.getJsonObject("upstream_pricing_override_json");
                            if (prior != null && prior.getJsonObject("tieredPricing") != null) {
                                override = (override == null ? new JsonObject() : override.copy())
                                        .put("tieredPricing", prior.getJsonObject("tieredPricing"));
                            }
                        }
                        if (override != null && override.containsKey("tieredPricing") && override.getValue("tieredPricing") == null) {
                            override = override.copy();
                            override.remove("tieredPricing");
                        }
                        if (override != null && override.isEmpty()) override = null;
                        JsonObject upstreamParams = target.getJsonObject("upstreamParams");
                        if (upstreamParams != null && upstreamParams.isEmpty()) upstreamParams = null;
                        if (old == null) {
                            insert.add(Tuple.of(routeId, providerId, model, weight, priority, override, upstreamParams, enabled));
                        } else {
                            update.add(Tuple.of(weight, priority, override, upstreamParams, enabled, old.getLong("id")));
                        }
                    }
                    for (Row row : existing.values()) remove.add(Tuple.of(row.getLong("id")));
                    return batch(conn, "DELETE FROM gw_route_target WHERE id=?", remove)
                            .compose(ignored -> batch(conn, """
                                    UPDATE gw_route_target SET weight=?,priority=?,upstream_pricing_override_json=?,
                                        upstream_params_json=?,enabled=?,updated_at=UTC_TIMESTAMP(3) WHERE id=?
                                    """, update))
                            .compose(ignored -> batch(conn, """
                                    INSERT INTO gw_route_target (route_id,provider_id,upstream_model,weight,priority,
                                        upstream_pricing_override_json,upstream_params_json,enabled,created_at,updated_at)
                                    VALUES (?,?,?,?,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                                    """, insert));
                });
    }

    private static Future<Void> batch(SqlClient conn, String statement, List<Tuple> rows) {
        return rows.isEmpty() ? Future.succeededFuture() : conn.preparedQuery(statement).executeBatch(rows).mapEmpty();
    }

    private static Future<JsonObject> view(SqlClient conn, Row row) {
        long id = row.getLong("id");
        String type = row.getString("route_type");
        String mode = row.getString("pricing_mode");
        var json = timestamps(row, new JsonObject().put("id", Long.toString(id)).put("modelCode", row.getString("model_code"))
                .put("displayName", row.getString("display_name")).put("routeType", type).put("pricingMode", mode)
                .put("defaultMaxTokens", type.equals("CHAT") ? row.getInteger("default_max_tokens") : null)
                .put("enabled", row.getBoolean("enabled"))
                .put("routingStrategy", row.getString("routing_strategy")).put("stickyTtlSec", row.getInteger("sticky_ttl_sec"))
                .put("description", row.getString("description")).put("capabilities", row.getJsonObject("capabilities_json"))
                .put("contextWindow", row.getInteger("context_window")).put("maxOutputTokens", row.getInteger("max_output_tokens"))
                .put("catalogVisible", row.getBoolean("catalog_visible")));
        if (mode.equals("TOKEN")) {
            for (int i = 0; i < PRICES.size(); i++) {
                String amount = stringAmount(row, PRICE_COLUMNS.get(i));
                json.put(PRICES.get(i), amount == null ? "0" : amount);
            }
            var config = row.getJsonObject("pricing_config_json");
            if (config != null) json.put("tieredPricing", config.getJsonObject("tieredPricing"));
        } else optionalObject(row, "pricing_config_json", json, "pricingConfigJson");
        return sql(conn, """
                SELECT t.*,p.protocol,p.vendor FROM gw_route_target t JOIN gw_provider p ON p.id=t.provider_id
                WHERE t.route_id=? ORDER BY t.priority,t.id
                """, id).map(rows -> {
            var targets = new JsonArray();
            for (Row target : rows) {
                var item = new JsonObject().put("providerId", Long.toString(target.getLong("provider_id")))
                        .put("upstreamModel", target.getString("upstream_model"))
                        .put("weight", target.getInteger("weight")).put("priority", target.getInteger("priority"))
                        .put("enabled", target.getBoolean("enabled")).put("providerProtocol", target.getString("protocol"))
                        .put("providerVendor", target.getString("vendor") == null ? "STANDARD" : target.getString("vendor"));
                var override = target.getJsonObject("upstream_pricing_override_json");
                if (override != null && !override.isEmpty()) item.put("upstreamPricingOverride", override);
                var upstreamParams = target.getJsonObject("upstream_params_json");
                if (upstreamParams != null && !upstreamParams.isEmpty()) item.put("upstreamParams", upstreamParams);
                targets.add(item);
            }
            return json.put("targets", targets);
        });
    }

    private static void validateUpstreamParams(Object raw, String path) {
        if (raw == null) return;
        if (!(raw instanceof JsonObject params)) throw ApiException.invalid(path, "Expected JSON object");
        Object dropRaw = params.getValue("dropClientParams");
        if (dropRaw != null) {
            if (!(dropRaw instanceof JsonArray dropArr))
                throw ApiException.invalid(path + "/dropClientParams", "Expected string array");
            for (Object item : dropArr) {
                if (!(item instanceof String s) || s.isBlank())
                    throw ApiException.invalid(path + "/dropClientParams", "Expected non-blank strings");
            }
        }
        Object orRaw = params.getValue("openrouter");
        if (orRaw == null) return;
        if (!(orRaw instanceof JsonObject or)) throw ApiException.invalid(path + "/openrouter", "Expected JSON object");
        String mergePolicy = or.getString("mergePolicy");
        if (mergePolicy != null && !mergePolicy.equals("OVERRIDE") && !mergePolicy.equals("DEFAULT_IF_ABSENT"))
            throw ApiException.invalid(path + "/openrouter/mergePolicy", "Must be OVERRIDE or DEFAULT_IF_ABSENT");
        Object providerRaw = or.getValue("provider");
        if (providerRaw != null && !(providerRaw instanceof JsonObject))
            throw ApiException.invalid(path + "/openrouter/provider", "Expected JSON object");
        Object transformsRaw = or.getValue("transforms");
        if (transformsRaw != null) {
            if (!(transformsRaw instanceof JsonArray trArr))
                throw ApiException.invalid(path + "/openrouter/transforms", "Expected string array");
            for (Object item : trArr) {
                if (!(item instanceof String s) || s.isBlank())
                    throw ApiException.invalid(path + "/openrouter/transforms", "Expected non-blank strings");
            }
        }
    }
}
