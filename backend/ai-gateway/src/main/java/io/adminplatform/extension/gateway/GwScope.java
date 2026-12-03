package io.adminplatform.extension.gateway;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.DataScope;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import java.util.HashSet;
import java.util.Set;

import static io.adminplatform.extension.gateway.GwHttpSupport.*;

record GwScope(DataScope kind, long userId, Set<Long> departments) {
    static void requireAll(Actor actor) {
        if (!actor.allDepartments()) throw ApiException.forbidden();
    }

    static Future<GwScope> keys(SqlClient db, Actor actor) {
        return resolve(db, actor, true);
    }

    static Future<GwScope> budgets(SqlClient db, Actor actor) {
        return resolve(db, actor, false).map(scope -> {
            if (scope.kind == DataScope.SELF) throw ApiException.forbidden();
            return scope;
        });
    }

    private static Future<GwScope> resolve(SqlClient db, Actor actor, boolean includeCustom) {
        long userId = id(actor.id(), "ownerUserId");
        if (actor.allDepartments()) return Future.succeededFuture(new GwScope(DataScope.ALL, userId, Set.of()));

        var custom = new HashSet<Long>();
        if (includeCustom) actor.customDepartmentIds().forEach(dept -> custom.add(id(dept, "deptId")));
        if (actor.deptId() == null || !actor.departmentIds().contains(actor.deptId())) {
            return Future.succeededFuture(new GwScope(custom.isEmpty() ? DataScope.SELF : DataScope.CUSTOM, userId, custom));
        }

        return sql(db, """
                WITH RECURSIVE governed(id) AS (
                    SELECT u.dept_id FROM sys_user u WHERE u.id=? AND u.dept_id IS NOT NULL AND EXISTS (
                        SELECT 1 FROM sys_user_role ur JOIN sys_role r ON r.id=ur.role_id
                        WHERE ur.user_id=u.id AND r.data_scope='DEPT'
                    )
                    UNION DISTINCT SELECT d.id FROM sys_dept d JOIN governed g ON d.parent_id=g.id
                ) SELECT id FROM governed
                """, userId).map(rows -> {
            for (Row row : rows) custom.add(row.getLong("id"));
            DataScope kind = rows.size() > 0 ? DataScope.DEPT : custom.isEmpty() ? DataScope.SELF : DataScope.CUSTOM;
            return new GwScope(kind, userId, Set.copyOf(custom));
        });
    }

    boolean seesDepartment(long deptId) {
        return kind == DataScope.ALL || departments.contains(deptId);
    }

    boolean seesUsage(long ownerId, long deptId) {
        return kind == DataScope.SELF ? userId == ownerId : seesDepartment(deptId);
    }

    void filterUsage(Filter filter) {
        if (kind == DataScope.SELF) filter.where("owner_user_id=?", userId);
        else filterDepartments(filter, "dept_id");
    }

    boolean managesKey(String type, long owner, long deptId) {
        return kind == DataScope.SELF ? type.equals("PERSONAL") && userId == owner : seesDepartment(deptId);
    }

    void requireKey(Row row) {
        if (!managesKey(row.getString("key_type"), row.getLong("owner_user_id"), row.getLong("dept_id")))
            throw ApiException.missing();
    }

    void filterKeys(Filter filter) {
        if (kind == DataScope.SELF) filter.where("key_type='PERSONAL' AND owner_user_id=?", userId);
        else filterDepartments(filter, "dept_id");
    }

    void filterDepartments(Filter filter, String column) {
        if (kind == DataScope.ALL) return;
        if (departments.isEmpty()) {
            filter.where("1=0");
            return;
        }
        String marks = String.join(",", java.util.Collections.nCopies(departments.size(), "?"));
        filter.where(column + " IN (" + marks + ")", departments.toArray());
    }
}
