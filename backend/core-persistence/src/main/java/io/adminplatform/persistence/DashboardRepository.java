package io.adminplatform.persistence;

import io.adminplatform.api.Actor;
import io.adminplatform.runtime.Utc;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;

public final class DashboardRepository {
    private final Pool pool;

    public DashboardRepository(Pool pool) { this.pool = pool; }

    public Future<JsonObject> summary(Actor actor) {
        var roles = new Sql.Filter();
        if (!actor.allDepartments()) roles.ids("id", actor.roleIds());
        return SqlTransactions.readOnly(pool, conn -> Sql.count(conn, "sys_user", UserRepository.scope(actor))
                .compose(users -> Sql.count(conn, "sys_user", UserRepository.scope(actor).add("enabled"))
                        .compose(enabled -> Sql.count(conn, "sys_dept", DeptRepository.scope(actor))
                                .compose(depts -> Sql.count(conn, "sys_role", roles).map(roleCount -> new JsonObject()
                                        .put("userCount", users).put("enabledUserCount", enabled).put("deptCount", depts)
                                        .put("roleCount", roleCount).put("generatedAt", Utc.now()))))));
    }
}
