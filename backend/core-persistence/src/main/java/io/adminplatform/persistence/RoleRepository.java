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
import java.util.Collection;
import java.util.List;

public final class RoleRepository {
    private static final String FIELDS = "id,code,name,level,data_scope,description,created_at,updated_at,created_by,updated_by";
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
        var results = new java.util.ArrayList<JsonObject>(rows.size());
        Future<Void> chain = Future.succeededFuture();
        for (Row row : rows) chain = chain.compose(ignored -> expand(conn, row).map(results::add).mapEmpty());
        return chain.map(ignored -> results);
    }

    private static Future<JsonObject> expand(SqlClient conn, Row row) {
        String id = Sql.text(row, "id");
        return Sql.query(conn, "SELECT dept_id FROM sys_role_dept WHERE role_id=? ORDER BY dept_id", Sql.id(id))
                .compose(depts -> Sql.query(conn, "SELECT menu_id FROM sys_role_menu WHERE role_id=? ORDER BY menu_id", Sql.id(id))
                        .map(menus -> Sql.json(row, FIELDS)
                                .put("deptIds", new JsonArray(Sql.map(depts, d -> Sql.text(d, "dept_id"))))
                                .put("menuIds", new JsonArray(Sql.map(menus, m -> Sql.text(m, "menu_id"))))));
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
