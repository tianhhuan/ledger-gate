package io.adminplatform.api;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record PageQuery(long page, int pageSize, String keyword, String sort, Map<String, Object> filters) {
    public PageQuery {
        filters = Collections.unmodifiableMap(new LinkedHashMap<>(filters));
    }

    public Object filter(String name) { return filters.get(name); }

    public long offset() {
        return page - 1 > Long.MAX_VALUE / pageSize ? Long.MAX_VALUE : (page - 1) * pageSize;
    }

    public JsonObject result(List<?> data, long total) {
        return new JsonObject().put("items", new JsonArray(data)).put("total", total)
                .put("page", page).put("pageSize", pageSize);
    }

    public JsonObject slice(List<?> data) {
        int start = (int) Math.min(offset(), data.size());
        return result(data.subList(start, Math.min(start + pageSize, data.size())), data.size());
    }
}
