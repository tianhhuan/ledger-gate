package io.adminplatform.extension.gateway;

import io.adminplatform.api.ApiException;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.LinkedHashSet;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.RouteType;

record GwKeyPolicy(JsonArray routeTypes, JsonArray cidrs, Integer maxConcurrentRequests) {
    static GwKeyPolicy read(JsonObject body, String path) {
        return new GwKeyPolicy(values(body, path, "allowedRouteTypes"),
                values(body, path, "allowedCidrs"), concurrentRequests(body, path));
    }

    static Integer concurrentRequests(JsonObject body, String path) {
        return integer(body, "maxConcurrentRequests", path, 1, 10_000);
    }

    static Integer integer(JsonObject body, String name, String path, int min, int max) {
        Object value = body == null ? null : body.getValue(name);
        if (value == null) return null;
        if (value instanceof Number number && number.doubleValue() == number.intValue()
                && number.intValue() >= min && number.intValue() <= max) return number.intValue();
        throw ApiException.invalid(path + name, "Must be an integer between " + min + " and " + max);
    }

    private static JsonArray values(JsonObject body, String path, String name) {
        if (!body.containsKey(name)) return new JsonArray();
        if (!(body.getValue(name) instanceof JsonArray array))
            throw ApiException.invalid(path + name, "Expected an array");
        boolean cidr = name.equals("allowedCidrs");
        if (cidr && array.size() > 64) throw ApiException.invalid(path + name, "Must contain at most 64 entries");

        var unique = new LinkedHashSet<String>();
        for (int i = 0; i < array.size(); i++) {
            try {
                if (!(array.getValue(i) instanceof String value)) throw new IllegalArgumentException();
                if (cidr) GwCidr.parse(value);
                else RouteType.valueOf(value);
                unique.add(value);
            } catch (IllegalArgumentException invalid) {
                throw ApiException.invalid(path + name + "/" + i,
                        cidr ? "Invalid numeric CIDR" : "Invalid route type");
            }
        }
        return new JsonArray(new java.util.ArrayList<>(unique));
    }
}
