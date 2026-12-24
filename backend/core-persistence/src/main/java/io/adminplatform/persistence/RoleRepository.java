package io.adminplatform.persistence;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.DataScope;
import io.adminplatform.api.PageQuery;
import io.adminplatform.api.WriteCommand;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class RoleRepository {
    private static final String FIELDS = "id,code,name,level,data_scope,description,created_at,updated_at,created_by,updated_by";
    static final int EXPAND_BATCH_SIZE = 200;
    private final Pool pool;

    public RoleRepository(Pool pool) { this.pool = pool; }

    public Future<JsonObject> list(Actor actor, PageQuery page) {
        var filter = new Sql.Filter().keyword(page.keyword(), "code", "name").eq("data_scope", page.filter("dataScope"));
        if (!actor.superAdmin()) filter.add("level>?", actor.roleLevel());
        return SqlTransactions.readOnly(pool, conn -> Sql.count(conn, "sys_role", filter).compose(total ->
                Sql.pageRows(conn, "sys_role", filter, page, "level,id", "level,code,name,id")
                        .compose(rows -> expandAll(conn, Sql.map(rows, r -> r))).map(items -> page.result(items, total))));
    }

    public Future<JsonArray> options(Actor actor) {
        return SqlTransactions.readOnly(pool, conn -> Sql.query(conn, "SELECT * FROM sys_role ORDER BY level,id")
                .compose(rows -> expandAll(conn, Sql.map(rows, r -> r)))
                .map(roles -> new JsonArray(roles.stream().filter(role -> canManage(actor, role))
                        .map(role -> Sql.pick(role, "id,code,name")).toList())));
    }

    public Future<JsonArray> userOptions(String user) {
        return Sql.query(pool, """
                SELECT r.id,r.code,r.name FROM sys_role r JOIN sys_user_role ur ON r.id=ur.role_id
                WHERE ur.user_id=? ORDER BY r.level,r.id
                """, Sql.id(user)).map(rows -> new JsonArray(Sql.map(rows, row -> Sql.json(row, "id,code,name"))));
    }

    public Future<JsonObject> get(Actor actor, String id) {
        return SqlTransactions.readOnly(pool, conn -> get(conn, id, false)).map(role -> {
            assertManage(actor, role);
            return role;
        });
    }

    private static Future<JsonObject> get(SqlClient conn, String id, boolean lock) {
        return Sql.required(conn, "SELECT * FROM sys_role WHERE id=?" + (lock ? " FOR UPDATE" : ""), Sql.id(id))
                .compose(row -> expand(conn, row));
    }

    private static Future<List<JsonObject>> expandAll(SqlClient conn, List<Row> rows) {
        return expandAll(conn, rows, EXPAND_BATCH_SIZE);
    }

    static Future<List<JsonObject>> expandAll(SqlClient conn, List<Row> rows, int batchSize) {
        if (batchSize <= 0) throw new IllegalArgumentException("batchSize must be positive");
        if (rows.isEmpty()) return Future.succeededFuture(List.of());
        var items = new LinkedHashMap<String, JsonObject>(rows.size());
        var roleIds = new ArrayList<String>(rows.size());
        for (Row row : rows) {
            JsonObject item = Sql.json(row, FIELDS)
                    .put("deptIds", new JsonArray())
                    .put("menuIds", new JsonArray());
            String id = item.getString("id");
            items.put(id, item);
            roleIds.add(id);
        }
        Future<Void> chain = Future.succeededFuture();
        for (int start = 0; start < roleIds.size(); start += batchSize) {
            List<String> batch = roleIds.subList(start, Math.min(start + batchSize, roleIds.size()));
            chain = chain.compose(ignored -> loadBatchAssociations(conn, items, batch));
        }
        return chain.map(ignored -> List.copyOf(items.values()));
    }

    private static Future<Void> loadBatchAssociations(SqlClient conn, Map<String, JsonObject> items, List<String> batch) {
        var deptFilter = new Sql.Filter().ids("role_id", batch);
        var menuFilter = new Sql.Filter().ids("role_id", batch);
        return Sql.query(conn, "SELECT role_id,dept_id FROM sys_role_dept" + deptFilter.where() + " ORDER BY role_id,dept_id",
                        deptFilter.args())
                .compose(depts -> {
                    depts.forEach(row -> addAssociation(items, row, "dept_id", "deptIds"));
                    return Sql.query(conn, "SELECT role_id,menu_id FROM sys_role_menu" + menuFilter.where() + " ORDER BY role_id,menu_id",
                            menuFilter.args());
                })
                .map(menus -> {
                    menus.forEach(row -> addAssociation(items, row, "menu_id", "menuIds"));
                    return null;
                });
    }

    private static void addAssociation(Map<String, JsonObject> items, Row row, String column, String field) {
        JsonObject item = items.get(Sql.text(row, "role_id"));
        if (item != null) item.getJsonArray(field).add(Sql.text(row, column));
    }

    private static Future<JsonObject> expand(SqlClient conn, Row row) {
        return expandAll(conn, List.of(row)).map(List::getFirst);
    }

    static List<String> ids(JsonObject json, String field) {
        return json.getJsonArray(field, new JsonArray()).stream().map(String.class::cast).toList();
    }

    private static boolean canManage(Actor actor, JsonObject role) {
        if (actor.superAdmin()) return true;
        if (role.getLong("level") <= actor.roleLevel() || !actor.menuIds().containsAll(ids(role, "menuIds"))) return false;
        return switch (DataScope.valueOf(role.getString("dataScope"))) {
            case ALL, DEPT -> actor.allDepartments();
            case CUSTOM -> actor.allDepartments() || actor.customDepartmentIds().containsAll(ids(role, "deptIds"));
            case SELF -> true;
        };
    }

    private static void assertManage(Actor actor, JsonObject role) {
        if (!canManage(actor, role)) throw ApiException.forbidden();
    }

    static Future<Void> assertAssignable(SqlConnection conn, Actor actor, Collection<String> ids) {
        Future<Void> checked = Future.succeededFuture();
        for (String id : ids.stream().sorted().toList()) {
            checked = checked.compose(ignored -> Sql.one(conn, "SELECT * FROM sys_role WHERE id=? FOR UPDATE", Sql.id(id))
                    .compose(row -> {
                        if (row == null) throw ApiException.invalid("roleIds", "Contains nonexistent roles");
                        return expand(conn, row);
                    }).map(role -> {
                        assertManage(actor, role);
                        return null;
                    }));
        }
        return checked;
    }

    public Future<JsonObject> save(Actor actor, String id, WriteCommand command) {
        return SqlTransactions.write(pool, conn -> {
            Future<JsonObject> before = id == null ? Future.succeededFuture(new JsonObject().put("level", 0L)
                    .put("dataScope", "SELF").put("description", null).put("deptIds", new JsonArray())
                    .put("menuIds", new JsonArray())) : get(conn, id, true).map(existing -> {
                        assertManage(actor, existing);
                        return Sql.pick(existing, "code,name,level,dataScope,description,deptIds,menuIds");
                    });
            return before.compose(existing -> {
                if ("SUPER_ADMIN".equals(existing.getString("code"))
                        && (!"SUPER_ADMIN".equals(command.fields().getOrDefault("code", "SUPER_ADMIN"))
                            || !"ALL".equals(command.fields().getOrDefault("dataScope", "ALL"))))
                    throw ApiException.conflict("The built-in administrator role must retain its code and data scope");
                var values = existing.mergeIn(command.json());
                var deptIds = ids(values, "deptIds");
                if ("CUSTOM".equals(values.getString("dataScope")) == deptIds.isEmpty())
                    throw ApiException.invalid("deptIds", "Only CUSTOM scope requires department IDs");
                assertManage(actor, values);
                values.remove("deptIds");
                values.remove("menuIds");
                values.put("updatedBy", actor.id());
                return Sql.requireIds(conn, "sys_dept", deptIds, "deptIds")
                        .compose(ignored -> id == null ? Sql.insert(conn, "sys_role", values.put("createdBy", actor.id()))
                                : Sql.update(conn, "sys_role", id, values).map(id))
                        .compose(saved -> Sql.replaceLinks(conn, "sys_role_dept", "role_id", "dept_id", saved, deptIds)
                                .compose(ignored -> get(conn, saved, false)));
            });
        });
    }

    public Future<JsonObject> assignMenus(Actor actor, String id, List<String> menuIds) {
        return SqlTransactions.write(pool, conn -> get(conn, id, true).compose(role -> {
            assertManage(actor, role);
            if (!actor.superAdmin() && !actor.menuIds().containsAll(menuIds)) throw ApiException.forbidden();
            return Sql.requireIds(conn, "sys_menu", menuIds, "menuIds")
                    .compose(ignored -> Sql.replaceLinks(conn, "sys_role_menu", "role_id", "menu_id", id, menuIds))
                    .compose(ignored -> Sql.update(conn, "sys_role", id, new JsonObject().put("updatedBy", actor.id())))
                    .compose(ignored -> get(conn, id, false));
        }));
    }

    public Future<Void> delete(Actor actor, String id) {
        return SqlTransactions.write(pool, conn -> get(conn, id, true).compose(role -> {
            assertManage(actor, role);
            if ("SUPER_ADMIN".equals(role.getString("code"))) throw ApiException.conflict("The built-in administrator role is protected");
            return Sql.query(conn, "DELETE FROM sys_role WHERE id=?", Sql.id(id));
        }).mapEmpty());
    }
}
