package io.adminplatform.persistence;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.PageQuery;
import io.adminplatform.api.WriteCommand;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import java.util.Set;
import java.util.function.Function;

public final class MenuRepository {
    private static final String MUTABLE = "parentId,type,title,routeName,path,componentKey,icon,permission,visible,keepAlive,sort,enabled";
    private static final String FIELDS = "id,parent_id,type,title,route_name,path,component_key,module_key,icon,permission,visible,keep_alive,sort,enabled,created_at,updated_at,created_by,updated_by";
    private final Pool pool;

    public MenuRepository(Pool pool) { this.pool = pool; }

    public Future<JsonObject> list(PageQuery page) {
        var filter = new Sql.Filter().eq("type", page.filter("type"))
                .eq("parent_id", Sql.id((String) page.filter("parentId")))
                .keyword(page.keyword(), "title", "route_name", "permission");
        return Sql.page(pool, "sys_menu", filter, page, "sort,id", "sort,title,createdAt,id", r -> Sql.json(r, FIELDS));
    }

    public Future<JsonObject> get(String id) {
        return Sql.required(pool, "SELECT * FROM sys_menu WHERE id=?", Sql.id(id)).map(row -> Sql.json(row, FIELDS));
    }

    public Future<JsonArray> tree() {
        return Sql.query(pool, "SELECT * FROM sys_menu ORDER BY sort,id")
                .map(rows -> Trees.build(Sql.map(rows, row -> Sql.json(row, FIELDS)), Function.identity()));
    }

    public Future<JsonObject> navigation(Actor actor, Set<String> enabledModules) {
        var filter = new Sql.Filter().add("enabled = 1 AND visible = 1 AND type <> 'BUTTON'")
                .in("module_key", enabledModules);
        if (!actor.superAdmin()) filter.ids("id", actor.menuIds());
        return Sql.query(pool, "SELECT * FROM sys_menu" + filter.where() + " ORDER BY sort,id", filter.args())
                .map(rows -> new JsonObject()
                        .put("items", Trees.build(Sql.map(rows, r -> Sql.json(r, FIELDS)),
                                node -> Sql.pick(node, "id,type,title,routeName,path,componentKey,icon,keepAlive,sort")))
                        .put("permissions", new JsonArray(actor.permissions().stream().sorted().toList())));
    }

    public Future<JsonObject> save(Actor actor, String id, WriteCommand command) {
        return SqlTransactions.write(pool, conn -> {
            Future<JsonObject> before = id == null ? Future.succeededFuture(new JsonObject()
                    .put("parentId", null).put("routeName", null).put("path", null).put("componentKey", null)
                    .put("icon", null).put("permission", null).put("enabled", true).put("visible", true)
                    .put("keepAlive", false).put("sort", 0))
                    : Sql.required(conn, "SELECT * FROM sys_menu WHERE id=? FOR UPDATE", Sql.id(id))
                            .map(row -> Sql.pick(Sql.json(row, FIELDS), MUTABLE));
            return before.compose(existing -> {
                if (id != null && !actor.superAdmin() && !actor.menuIds().contains(id)) throw ApiException.forbidden();
                JsonObject values = existing.mergeIn(command.json()).put("updatedBy", actor.id());
                String type = values.getString("type");
                String permission = values.getString("permission");
                String parent = values.getString("parentId");
                boolean button = type.equals("BUTTON");
                if (button != (permission != null)
                        || button && (values.getValue("routeName") != null || values.getValue("path") != null)
                        || !button && (values.getValue("routeName") == null || values.getValue("path") == null)
                        || type.equals("PAGE") != (values.getValue("componentKey") != null))
                    throw ApiException.invalid("type", "Menu fields do not match the menu type");
                if (!actor.superAdmin() && (permission != null && !actor.permits(permission)
                        || parent != null && !actor.menuIds().contains(parent))) throw ApiException.forbidden();

                Future<Void> children = id == null ? Future.succeededFuture() : Sql.one(conn,
                        "SELECT id FROM sys_menu WHERE parent_id=? AND (?='BUTTON' OR (type='BUTTON' AND ?<>'PAGE')) LIMIT 1",
                        Sql.id(id), type, type).map(child -> {
                    if (child != null) throw ApiException.conflict("Existing children prevent this menu type");
                    return null;
                });
                return children.compose(ignored -> Trees.validateParent(conn, "sys_menu", id, parent, button))
                        .compose(ignored -> id == null ? Sql.insert(conn, "sys_menu", values.put("createdBy", actor.id()))
                                : Sql.update(conn, "sys_menu", id, values).map(id))
                        .compose(saved -> Sql.required(conn, "SELECT * FROM sys_menu WHERE id=?", Sql.id(saved)))
                        .map(row -> Sql.json(row, FIELDS));
            });
        });
    }

    public Future<Void> delete(Actor actor, String id) {
        return SqlTransactions.write(pool, conn -> Sql.required(conn, "SELECT id FROM sys_menu WHERE id=? FOR UPDATE", Sql.id(id))
                .compose(row -> {
                    if (!actor.superAdmin() && !actor.menuIds().contains(id)) throw ApiException.forbidden();
                    return Sql.query(conn, "DELETE FROM sys_menu WHERE id=?", Sql.id(id));
                }).mapEmpty());
    }
}
