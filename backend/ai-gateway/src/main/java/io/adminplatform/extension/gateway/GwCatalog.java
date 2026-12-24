package io.adminplatform.extension.gateway;

import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static io.adminplatform.extension.gateway.GwHttpSupport.Filter;
import static io.adminplatform.extension.gateway.GwHttpSupport.sql;
import static io.adminplatform.extension.gateway.GwHttpSupport.stringAmount;

final class GwCatalog {
    private static final String HEALTH_SQL = """
            SELECT model_code,
                   COUNT(*) AS req_count,
                   COALESCE(SUM(CASE WHEN status_code >= 200 AND status_code < 300 AND error_code IS NULL THEN 1 ELSE 0 END), 0) AS success_count,
                   AVG(ttft_ms) AS avg_ttft
            FROM gw_usage_log
            WHERE created_at >= UTC_TIMESTAMP(3) - INTERVAL 1 HOUR
            GROUP BY model_code
            """;

    private final Pool pool;
    private final Supplier<GwConfigSnapshot> snapshots;
    private final GwKeyCooldownTracker cooldowns;
    private final GwCircuitBreaker breaker;

    GwCatalog(Pool pool, Supplier<GwConfigSnapshot> snapshots, GwKeyCooldownTracker cooldowns) {
        this(pool, snapshots, cooldowns, null);
    }

    GwCatalog(Pool pool, Supplier<GwConfigSnapshot> snapshots, GwKeyCooldownTracker cooldowns, GwCircuitBreaker breaker) {
        this.breaker = breaker;
        this.pool = pool;
        this.snapshots = snapshots;
        this.cooldowns = cooldowns;
    }

    Future<JsonArray> listModels(RoutingContext ctx) {
        Map<String, Object> params = ctx.get("parameters");
        String routeType = (String) params.get("routeType");
        String keyword = (String) params.get("keyword");
        String capability = (String) params.get("capability");

        var filter = new Filter()
                .where("enabled=1")
                .where("catalog_visible=1");
        if (routeType != null) {
            filter.where("route_type=?", routeType);
        }
        if (keyword != null && !keyword.isBlank()) {
            filter.keyword("(model_code LIKE ? ESCAPE '!' OR display_name LIKE ? ESCAPE '!' OR COALESCE(description,'') LIKE ? ESCAPE '!')",
                    keyword.trim());
        }

        String query = "SELECT model_code,display_name,route_type,pricing_mode," +
                "input_price_nano_usd,output_price_nano_usd,reasoning_price_nano_usd," +
                "cache_read_price_nano_usd,cache_write_price_nano_usd,pricing_config_json," +
                "description,capabilities_json,context_window,max_output_tokens " +
                "FROM gw_model_route" + filter.whereClause() + " ORDER BY id ASC";

        return pool.withConnection(conn -> sql(conn, query, filter.params().toArray())
                .compose(routeRows -> sql(conn, HEALTH_SQL).map(healthRows -> {
                    Map<String, ModelHealth> healthByModel = new HashMap<>();
                    for (Row row : healthRows) {
                        long reqCount = row.getLong("req_count");
                        long successCount = ((Number) row.getValue("success_count")).longValue();
                        Object avgTtft = row.getValue("avg_ttft");
                        Integer avgTtftMs = avgTtft instanceof Number num
                                ? (int) Math.round(num.doubleValue())
                                : null;
                        Double successRatePct = reqCount > 0
                                ? Math.round(successCount * 10000.0 / reqCount) / 100.0
                                : null;
                        healthByModel.put(row.getString("model_code"),
                                new ModelHealth(reqCount, successRatePct, avgTtftMs));
                    }

                    GwConfigSnapshot snapshot = snapshots.get();
                    var items = new JsonArray();
                    for (Row row : routeRows) {
                        JsonObject capabilities = row.getJsonObject("capabilities_json");
                        if (capability != null && (capabilities == null || !Boolean.TRUE.equals(capabilities.getBoolean(capability)))) {
                            continue;
                        }
                        String modelCode = row.getString("model_code");
                        String modelRouteType = row.getString("route_type");
                        String pricingMode = row.getString("pricing_mode");
                        boolean tokenMode = "TOKEN".equals(pricingMode);
                        JsonObject pricingConfig = row.getJsonObject("pricing_config_json");
                        JsonObject tieredPricing = tokenMode && pricingConfig != null
                                ? pricingConfig.getJsonObject("tieredPricing")
                                : null;
                        String unitPriceNanoUsd = !tokenMode && pricingConfig != null
                                ? pricingConfig.getString("unitPriceNanoUsd")
                                : null;
                        ModelHealth health = healthByModel.get(modelCode);

                        var item = new JsonObject()
                                .put("modelCode", modelCode)
                                .put("displayName", row.getString("display_name"))
                                .put("routeType", modelRouteType)
                                .put("pricingMode", pricingMode)
                                .put("description", row.getString("description"))
                                .put("capabilities", capabilities)
                                .put("contextWindow", row.getInteger("context_window"))
                                .put("maxOutputTokens", row.getInteger("max_output_tokens"))
                                .put("inputPriceNanoUsd", tokenMode ? zeroIfNull(stringAmount(row, "input_price_nano_usd")) : "0")
                                .put("outputPriceNanoUsd", tokenMode ? zeroIfNull(stringAmount(row, "output_price_nano_usd")) : "0")
                                .put("reasoningPriceNanoUsd", tokenMode ? stringAmount(row, "reasoning_price_nano_usd") : null)
                                .put("cacheReadPriceNanoUsd", tokenMode ? zeroIfNull(stringAmount(row, "cache_read_price_nano_usd")) : "0")
                                .put("cacheWritePriceNanoUsd", tokenMode ? zeroIfNull(stringAmount(row, "cache_write_price_nano_usd")) : "0")
                                .put("tieredPricing", tieredPricing)
                                .put("unitPriceNanoUsd", unitPriceNanoUsd)
                                .put("supportedProtocols", new JsonArray(supportedProtocols(modelRouteType)))
                                .put("available", isAvailable(snapshot, modelCode))
                                .put("recentRequestCount1h", health == null ? 0L : health.requestCount())
                                .put("recentSuccessRatePct1h", health == null ? null : health.successRatePct())
                                .put("recentAvgTtftMs1h", health == null ? null : health.avgTtftMs());
                        items.add(item);
                    }
                    return items;
                })));
    }

    boolean isAvailable(GwConfigSnapshot snapshot, String modelCode) {
        if (snapshot == null) return false;
        GwConfigSnapshot.Route route = snapshot.routes().get(modelCode);
        if (route == null) return false;
        List<GwConfigSnapshot.Target> targets = snapshot.targets().getOrDefault(route.id(), List.of());
        for (GwConfigSnapshot.Target target : targets) {
            if (breaker != null && breaker.cooling(target.id(), System.nanoTime())) continue;
            if (!GwUpstreamAdapter.forProtocol(target.provider().protocol()).supports(route.type())) {
                continue;
            }
            for (GwConfigSnapshot.ProviderKey key : target.provider().keys()) {
                if (!cooldowns.isCoolingDown(key.id(), target.model())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<String> supportedProtocols(String routeType) {
        return switch (routeType) {
            case "CHAT" -> List.of("OPENAI", "OPENAI_RESPONSES", "ANTHROPIC", "GEMINI");
            case "EMBEDDING", "IMAGE", "VIDEO" -> List.of("OPENAI", "GEMINI");
            case "AUDIO_STT", "AUDIO_TTS" -> List.of("OPENAI");
            default -> List.of();
        };
    }

    private static String zeroIfNull(String value) {
        return value == null ? "0" : value;
    }

    private record ModelHealth(long requestCount, Double successRatePct, Integer avgTtftMs) {}
}
