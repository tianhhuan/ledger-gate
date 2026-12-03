package io.adminplatform.http;

import io.adminplatform.api.ApiException;
import io.adminplatform.api.PageQuery;
import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class Listings {
    private Listings() {}

    static boolean matches(String keyword, String... values) {
        if (keyword == null) return true;
        String needle = keyword.toLowerCase(Locale.ROOT);
        for (String value : values) if (value != null && value.toLowerCase(Locale.ROOT).contains(needle)) return true;
        return false;
    }

    static Comparator<JsonObject> order(PageQuery page, String defaults, String allowed, String stable) {
        var fields = new ArrayList<>(List.of((page.sort() == null ? defaults : page.sort()).split(",")));
        if (!fields.contains(stable) && !fields.contains("-" + stable)) fields.add(stable);
        var supported = Set.of(allowed.split(","));
        Comparator<JsonObject> result = (first, second) -> 0;
        for (String field : fields) {
            boolean descending = field.startsWith("-");
            String name = descending ? field.substring(1) : field;
            if (!supported.contains(name)) throw ApiException.invalid("sort", "Unsupported sort field " + name);
            Comparator<JsonObject> sorting = Comparator.comparing(json -> json.getString(name));
            result = result.thenComparing(descending ? sorting.reversed() : sorting);
        }
        return result;
    }
}
