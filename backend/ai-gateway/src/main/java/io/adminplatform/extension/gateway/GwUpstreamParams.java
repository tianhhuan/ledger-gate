package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.List;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;

/**
 * Applies model/target-level upstream parameters (e.g. OpenRouter provider routing)
 * and strips unsupported vendor-specific parameters when routing to standard providers.
 */
final class GwUpstreamParams {
    private static final List<String> DEFAULT_DROP_PARAMS = List.of("provider", "transforms", "models", "route");

    private GwUpstreamParams() {}

    static void apply(JsonObject payload, Target target) {
        if (payload == null || target == null) return;
        JsonObject params = target.upstreamParams();
        if (target.provider().vendor() != Vendor.OPENROUTER) {
            stripUnsupported(payload, params);
            return;
        }
        if (params == null) return;
        JsonObject openrouter = params.getJsonObject("openrouter");
        if (openrouter == null || openrouter.isEmpty()) return;

        boolean override = !"DEFAULT_IF_ABSENT".equalsIgnoreCase(openrouter.getString("mergePolicy"));
        JsonObject configuredProvider = openrouter.getJsonObject("provider");
        if (configuredProvider != null && !configuredProvider.isEmpty()) {
            applyProviderRouting(payload, configuredProvider, override);
        }
        JsonArray configuredTransforms = openrouter.getJsonArray("transforms");
        if (configuredTransforms != null && !configuredTransforms.isEmpty()
                && (override || !payload.containsKey("transforms"))) {
            payload.put("transforms", configuredTransforms.copy());
        }
    }

    private static void applyProviderRouting(JsonObject payload, JsonObject configured, boolean override) {
        Object existing = payload.getValue("provider");
        if (!(existing instanceof JsonObject clientProvider)) {
            payload.put("provider", configured.copy());
            return;
        }
        JsonObject merged = clientProvider.copy();
        for (var entry : configured) {
            if (override || !merged.containsKey(entry.getKey())) {
                Object val = entry.getValue();
                merged.put(entry.getKey(), val instanceof JsonObject o ? o.copy() : val instanceof JsonArray a ? a.copy() : val);
            }
        }
        payload.put("provider", merged);
    }

    private static void stripUnsupported(JsonObject payload, JsonObject params) {
        JsonArray customDrop = params == null ? null : params.getJsonArray("dropClientParams");
        if (customDrop != null) {
            for (Object item : customDrop) {
                if (item instanceof String field && !field.isBlank()) {
                    payload.remove(field);
                }
            }
            return;
        }
        for (String field : DEFAULT_DROP_PARAMS) {
            payload.remove(field);
        }
    }
}
