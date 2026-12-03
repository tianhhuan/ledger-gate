package io.adminplatform.persistence;

import io.adminplatform.api.ApiException;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.SqlConnection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Function;

final class Trees {
    private Trees() {}

    static JsonArray build(List<JsonObject> rows, Function<JsonObject, JsonObject> projection) {
        var nodes = new LinkedHashMap<String, JsonObject>();
        rows.forEach(row -> nodes.put(row.getString("id"), projection.apply(row).put("children", new JsonArray())));
        var roots = new JsonArray();
        for (JsonObject row : rows) {
            JsonObject node = nodes.get(row.getString("id"));
            JsonObject parent = nodes.get(row.getString("parentId"));
            if (parent == null) roots.add(node);
            else parent.getJsonArray("children").add(node);
        }
        return roots;
    }

    static Future<Void> validateParent(SqlConnection conn, String table, String nodeId, String parent, boolean button) {
        if (parent == null && button) return Future.failedFuture(ApiException.invalid("parentId", "A button requires a page parent"));
        var visited = new HashSet<String>();
        if (nodeId != null) visited.add(nodeId);
        return ancestors(conn, table, parent, visited, button);
    }

    // The node and each ancestor stay locked through commit. Competing cyclic moves cannot both commit.
    private static Future<Void> ancestors(SqlConnection conn, String table, String parent,
                                          HashSet<String> visited, boolean button) {
        if (parent == null) return Future.succeededFuture();
        if (!visited.add(parent)) return Future.failedFuture(ApiException.conflict("Tree changes cannot create a cycle"));
        return Sql.one(conn, "SELECT * FROM " + table + " WHERE id=? FOR UPDATE", Sql.id(parent)).compose(row -> {
            if (row == null) return Future.failedFuture(ApiException.invalid("parentId", "Parent does not exist"));
            if (table.equals("sys_menu") && ("BUTTON".equals(row.getString("type"))
                    || button && !"PAGE".equals(row.getString("type"))))
                return Future.failedFuture(ApiException.invalid("parentId", "Invalid parent menu type"));
            return ancestors(conn, table, Sql.text(row, "parent_id"), visited, false);
        });
    }
}
