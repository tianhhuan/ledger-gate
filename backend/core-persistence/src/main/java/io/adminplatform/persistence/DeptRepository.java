package io.adminplatform.persistence;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.PageQuery;
import io.adminplatform.api.WriteCommand;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import java.util.function.Function;

public final class DeptRepository {
    private static final String FIELDS = "id,parent_id,name,sort,enabled,created_at,updated_at,created_by,updated_by";
    private final Pool pool;

    public DeptRepository(Pool pool) { this.pool = pool; }

    static Sql.Filter scope(Actor actor) {
        var filter = new Sql.Filter();
        if (!actor.allDepartments()) filter.ids("id", actor.departmentIds());
        return filter;
    }

    public Future<JsonObject> list(Actor actor, PageQuery page) {
        var filter = scope(actor).eq("parent_id", Sql.id((String) page.filter("parentId")))
                .eq("enabled", page.filter("enabled")).keyword(page.keyword(), "name");
        return Sql.page(pool, "sys_dept", filter, page, "sort,id", "sort,name,createdAt,id", r -> Sql.json(r, FIELDS));
    }

    public Future<JsonArray> tree(Actor actor) {
        var filter = scope(actor);
        return Sql.query(pool, "SELECT * FROM sys_dept" + filter.where() + " ORDER BY sort,id", filter.args())
                .map(rows -> Trees.build(Sql.map(rows, row -> Sql.json(row, FIELDS)), Function.identity()));
    }

    public Future<JsonObject> get(Actor actor, String id) {
        if (!actor.seesDepartment(id)) return Future.failedFuture(ApiException.missing());
        return Sql.required(pool, "SELECT * FROM sys_dept WHERE id=?", Sql.id(id)).map(row -> Sql.json(row, FIELDS));
    }

    public Future<JsonObject> save(Actor actor, String id, WriteCommand command) {
        return SqlTransactions.write(pool, conn -> {
            Future<JsonObject> before = id == null ? Future.succeededFuture(new JsonObject()
                    .put("parentId", null).put("enabled", true).put("sort", 0))
                    : Sql.required(conn, "SELECT * FROM sys_dept WHERE id=? FOR UPDATE", Sql.id(id))
                            .map(row -> Sql.pick(Sql.json(row, FIELDS), "parentId,name,sort,enabled"));
            return before.compose(existing -> {
                if (id != null && !actor.seesDepartment(id)) throw ApiException.missing();
                JsonObject values = existing.mergeIn(command.json()).put("updatedBy", actor.id());
                String parent = values.getString("parentId");
                if (!actor.allDepartments() && (parent == null || !actor.seesDepartment(parent))) throw ApiException.forbidden();
                return Trees.validateParent(conn, "sys_dept", id, parent, false)
                        .compose(ignored -> id == null ? Sql.insert(conn, "sys_dept", values.put("createdBy", actor.id()))
                                : Sql.update(conn, "sys_dept", id, values).map(id))
                        .compose(saved -> Sql.required(conn, "SELECT * FROM sys_dept WHERE id=?", Sql.id(saved)))
                        .map(row -> Sql.json(row, FIELDS));
            });
        });
    }

    public Future<Void> delete(Actor actor, String id) {
        if (!actor.seesDepartment(id)) return Future.failedFuture(ApiException.missing());
        return SqlTransactions.write(pool, conn -> Sql.required(conn, "SELECT id FROM sys_dept WHERE id=? FOR UPDATE", Sql.id(id))
                .compose(row -> Sql.query(conn, "DELETE FROM sys_dept WHERE id=?", Sql.id(id))).mapEmpty());
    }
}
