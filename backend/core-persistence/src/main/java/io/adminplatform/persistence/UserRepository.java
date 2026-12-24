package io.adminplatform.persistence;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.DataScope;
import io.adminplatform.api.IdentityDirectory;
import io.adminplatform.api.ModuleRegistry;
import io.adminplatform.api.PageQuery;
import io.adminplatform.api.WriteCommand;
import io.adminplatform.api.UserLifecycle;
import io.vertx.core.eventbus.EventBus;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

public final class UserRepository implements IdentityDirectory {
    private static final String FIELDS = "id,username,dept_id,nickname,email,phone,gender,enabled,avatar_url,is_super_admin,pwd_reset_at,created_at,updated_at,created_by,updated_by";
    private static final String PROFILE = "id,username,nickname,email,phone,gender,deptId,avatarUrl,isSuperAdmin,pwdResetAt,updatedAt";
    private static final String ACTIVE = "deleted_at IS NULL AND enabled AND NOT EXISTS "
            + "(SELECT 1 FROM sys_user_tombstone t WHERE t.user_id=sys_user.id AND t.last_version>=sys_user.auth_version)";
    private final Pool pool;
    private final EventBus eventBus;
    private final ModuleRegistry modules;

    public UserRepository(Pool pool, EventBus eventBus, ModuleRegistry modules) {
        this.pool = pool;
        this.eventBus = eventBus;
        this.modules = modules;
    }

    @Override public Future<Credentials> credentials(String username) {
        return Sql.one(pool, "SELECT * FROM sys_user WHERE username=? AND deleted_at IS NULL", username).map(row -> row == null
                ? null : new Credentials(Sql.text(row, "id"), row.getString("username"), row.getString("password_hash"),
                Sql.text(row, "auth_version"), row.getBoolean("enabled")));
    }

    @Override public Future<String> activeVersion(String id) {
        return Sql.one(pool, "SELECT auth_version FROM sys_user WHERE id=? AND " + ACTIVE, Sql.id(id))
                .map(row -> row == null ? null : Sql.text(row, "auth_version"));
    }

    @Override public Future<Actor> actor(String id) {
        return SqlTransactions.readOnly(pool, conn -> Sql.one(conn, "SELECT * FROM sys_user WHERE id=? AND " + ACTIVE, Sql.id(id))
                .compose(user -> user == null ? Future.failedFuture(ApiException.unauthorized()) : loadActor(conn, user, id)));
    }

    private Future<Actor> loadActor(SqlConnection conn, Row user, String id) {
        boolean admin = user.getBoolean("is_super_admin");
        String dept = Sql.text(user, "dept_id");
        return Sql.query(conn, """
                SELECT r.id,r.level,r.data_scope FROM sys_role r
                JOIN sys_user_role ur ON ur.role_id=r.id WHERE ur.user_id=?
                """, Sql.id(id)).compose(roles -> {
            long level = Long.MAX_VALUE;
            boolean all = admin;
            var roleIds = new HashSet<String>();
            var departments = new HashSet<String>();
            var customDepartments = new HashSet<String>();
            boolean custom = false;
            for (Row role : roles) {
                roleIds.add(Sql.text(role, "id"));
                level = Math.min(level, role.getLong("level"));
                switch (DataScope.valueOf(role.getString("data_scope"))) {
                    case ALL -> all = true;
                    case DEPT -> { if (dept != null) departments.add(dept); }
                    case CUSTOM -> custom = true;
                    case SELF -> { }
                }
            }
            final long effectiveLevel = level;
            final boolean allDepartments = all;
            Future<?> scopes = !custom || all ? Future.succeededFuture() : Sql.query(conn, """
                    WITH RECURSIVE scope_depts(id) AS (
                        SELECT rd.dept_id FROM sys_role_dept rd JOIN sys_user_role ur ON ur.role_id=rd.role_id
                        JOIN sys_role r ON r.id=rd.role_id WHERE ur.user_id=? AND r.data_scope='CUSTOM'
                        UNION DISTINCT SELECT d.id FROM sys_dept d JOIN scope_depts s ON s.id=d.parent_id
                    ) SELECT id FROM scope_depts
                    """, Sql.id(id)).map(rows -> {
                rows.forEach(row -> customDepartments.add(Sql.text(row, "id")));
                departments.addAll(customDepartments);
                return null;
            });
            String grants = admin ? "SELECT m.id,m.permission,m.enabled FROM sys_menu m" : """
                    SELECT DISTINCT m.id,m.permission,m.enabled FROM sys_menu m
                    JOIN sys_role_menu rm ON rm.menu_id=m.id JOIN sys_user_role ur ON ur.role_id=rm.role_id
                    """;
            var filter = new Sql.Filter().in("m.module_key", modules.enabledKeys());
            if (!admin) filter.eq("ur.user_id", Sql.id(id));
            return scopes.compose(ignored -> Sql.query(conn, grants + filter.where(), filter.args()))
                    .map(menus -> {
                        var menuIds = new HashSet<String>();
                        var permissions = new HashSet<String>();
                        for (Row menu : menus) {
                            // Retain assigned IDs for delegation checks, but only enabled buttons authorize requests.
                            menuIds.add(Sql.text(menu, "id"));
                            if (menu.getBoolean("enabled") && menu.getString("permission") != null)
                                permissions.add(menu.getString("permission"));
                        }
                        return new Actor(id, user.getString("username"), dept, admin, Sql.text(user, "auth_version"),
                                effectiveLevel, allDepartments, departments, customDepartments, roleIds, menuIds, permissions);
                    });
        });
    }

    static Sql.Filter scope(Actor actor) {
        var filter = new Sql.Filter().add("deleted_at IS NULL");
        if (actor.allDepartments()) return filter;
        if (actor.departmentIds().isEmpty()) return filter.eq("id", Sql.id(actor.id()));
        var args = new ArrayList<Object>();
        args.add(Sql.id(actor.id()));
        actor.departmentIds().forEach(id -> args.add(Sql.id(id)));
        return filter.add("id=? OR dept_id IN (" + Sql.marks(actor.departmentIds().size()) + ")", args.toArray());
    }

    public Future<java.util.Set<String>> visibleSessionUsers(Actor actor, List<String> ids) {
        if (ids.isEmpty()) return Future.succeededFuture(java.util.Set.of());
        var filter = scope(actor).add("enabled").ids("id", ids);
        return Sql.query(pool, "SELECT id FROM sys_user" + filter.where(), filter.args())
                .map(rows -> java.util.Set.copyOf(Sql.map(rows, row -> Sql.text(row, "id"))));
    }

    public Future<JsonObject> list(Actor actor, PageQuery page) {
        var filter = scope(actor).eq("dept_id", Sql.id((String) page.filter("deptId")))
                .eq("enabled", page.filter("enabled")).keyword(page.keyword(), "username", "nickname", "email", "phone");
        if (page.filter("from") instanceof String start) filter.add("created_at>=?", Sql.utc(start));
        if (page.filter("to") instanceof String end) filter.add("created_at<?", Sql.utc(end));
        return SqlTransactions.readOnly(pool, conn -> Sql.count(conn, "sys_user", filter)
                .compose(total -> Sql.pageRows(conn, "sys_user", filter, page, "-createdAt,-id", "username,nickname,createdAt,updatedAt,id")
                        .compose(rows -> expandAll(conn, Sql.map(rows, r -> r)))
                        .map(items -> page.result(items, total))));
    }

    public Future<JsonObject> get(Actor actor, String id) {
        return SqlTransactions.readOnly(pool, conn -> find(conn, id, false).compose(row -> {
            assertVisible(actor, row);
            return expand(conn, row);
        }));
    }

    private static Future<Row> find(SqlClient conn, String id, boolean lock) {
        return Sql.required(conn, "SELECT * FROM sys_user WHERE id=? AND deleted_at IS NULL"
                + (lock ? " FOR UPDATE" : ""), Sql.id(id));
    }

    private static void assertVisible(Actor actor, Row user) {
        if (!actor.seesUser(Sql.text(user, "id"), Sql.text(user, "dept_id"))) throw ApiException.missing();
    }

    private Future<Void> assertManage(SqlConnection conn, Actor actor, Row user) {
        assertVisible(actor, user);
        if (actor.superAdmin()) return Future.succeededFuture();
        if (user.getBoolean("is_super_admin") || actor.id().equals(Sql.text(user, "id"))) throw ApiException.forbidden();
        return Sql.query(conn, "SELECT role_id FROM sys_user_role WHERE user_id=?", Sql.id(Sql.text(user, "id"))).compose(roles ->
                    RoleRepository.assertAssignable(conn, actor, Sql.map(roles, row -> Sql.text(row, "role_id"))));
    }

    private static Future<List<JsonObject>> expandAll(SqlClient conn, List<Row> rows) {
        if (rows.isEmpty()) return Future.succeededFuture(List.of());
        var items = new java.util.LinkedHashMap<String, JsonObject>();
        for (Row row : rows) {
            JsonObject item = Sql.json(row, FIELDS).put("roleIds", new JsonArray());
            items.put(item.getString("id"), item);
        }
        var filter = new Sql.Filter().ids("user_id", items.keySet());
        return Sql.query(conn, "SELECT user_id,role_id FROM sys_user_role" + filter.where() + " ORDER BY role_id", filter.args())
                .map(links -> {
                    links.forEach(link -> items.get(Sql.text(link, "user_id")).getJsonArray("roleIds").add(Sql.text(link, "role_id")));
                    return List.copyOf(items.values());
                });
    }

    private static Future<JsonObject> expand(SqlClient conn, Row row) {
        return expandAll(conn, List.of(row)).map(List::getFirst);
    }

    public Future<JsonObject> save(Actor actor, String id, WriteCommand command, String passwordHash) {
        String[] oldDept = new String[1];
        return SqlTransactions.write(pool, conn -> {
            Future<Void> checked = id == null ? Future.succeededFuture()
                    : find(conn, id, true).compose(row -> {
                        oldDept[0] = Sql.text(row, "dept_id");
                        return assertManage(conn, actor, row);
                    });
            return checked.compose(ignored -> {
                JsonObject values = command.json().put("updatedBy", actor.id());
                boolean changeRoles = id == null || values.containsKey("roleIds");
                var roles = RoleRepository.ids(values, "roleIds");
                values.remove("roleIds");
                values.remove("password");
                if (values.containsKey("deptId") || id == null) {
                    String dept = values.getString("deptId");
                    if (!actor.seesDepartment(dept)) throw ApiException.forbidden();
                }
                String dept = values.getString("deptId");
                Future<Void> department = dept == null ? Future.succeededFuture()
                        : Sql.requireIds(conn, "sys_dept", List.of(dept), "deptId");
                if (id == null) values.put("createdBy", actor.id()).put("passwordHash", passwordHash);
                return department.compose(v -> RoleRepository.assertAssignable(conn, actor, roles))
                        .compose(v -> id == null ? Sql.insert(conn, "sys_user", values) : Sql.update(conn, "sys_user", id, values).map(id))
                        .compose(saved -> (changeRoles ? Sql.replaceLinks(conn, "sys_user_role", "user_id", "role_id", saved, roles)
                                : Future.succeededFuture()).compose(v -> find(conn, saved, false)).compose(row -> expand(conn, row))
                                .map(result -> new SaveResult(result, oldDept[0])));
            });
        }).map(saved -> {
            String newDept = saved.value.getString("deptId");
            if (id != null && !java.util.Objects.equals(saved.oldDept, newDept))
                publish(UserLifecycle.USER_DEPT_CHANGED, id, saved.oldDept, newDept);
            return saved.value;
        });
    }

    private record SaveResult(JsonObject value, String oldDept) {}

    private void publish(String type, String id, String oldDept, String newDept) {
        if (eventBus == null) return;
        eventBus.publish(UserLifecycle.ADDRESS, new JsonObject().put("eventType", type).put("userId", id)
                .put("oldDeptId", oldDept).put("newDeptId", newDept).put("occurredAt", java.time.Instant.now().toString()));
    }

    public Future<List<String>> delete(Actor actor, List<String> ids) {
        var departments = new java.util.LinkedHashMap<String, String>();
        return SqlTransactions.write(pool, conn -> {
            Future<Void> chain = Future.succeededFuture();
            for (String id : ids.stream().sorted().toList()) {
                chain = chain.compose(ignored -> find(conn, id, true).compose(user -> {
                    if (actor.id().equals(id) || user.getBoolean("is_super_admin"))
                        throw ApiException.conflict("Cannot delete the current account or a super administrator");
                    departments.put(id, Sql.text(user, "dept_id"));
                    return assertManage(conn, actor, user);
                }).compose(v -> Sql.query(conn, """
                        UPDATE sys_user SET enabled=FALSE,deleted_at=UTC_TIMESTAMP(3),auth_version=auth_version+1,updated_by=? WHERE id=?
                        """, Sql.id(actor.id()), Sql.id(id))).compose(v -> Sql.query(conn, """
                        INSERT INTO sys_user_tombstone (user_id,last_version,deleted_at)
                        SELECT id,auth_version,deleted_at FROM sys_user WHERE id=?
                        ON DUPLICATE KEY UPDATE last_version=GREATEST(last_version,(SELECT auth_version FROM sys_user WHERE id=?)),
                        deleted_at=UTC_TIMESTAMP(3)
                        """, Sql.id(id), Sql.id(id))).mapEmpty());
            }
            return chain.map(ids);
        }).map(deleted -> {
            deleted.forEach(id -> publish(UserLifecycle.USER_DELETED, id, departments.get(id), null));
            return deleted;
        });
    }

    public Future<JsonObject> status(Actor actor, String id, boolean enabled) {
        boolean[] wasEnabled = new boolean[1];
        String[] dept = new String[1];
        return SqlTransactions.write(pool, conn -> find(conn, id, true).compose(user -> {
            wasEnabled[0] = user.getBoolean("enabled");
            dept[0] = Sql.text(user, "dept_id");
            if (!enabled && (actor.id().equals(id) || user.getBoolean("is_super_admin")))
                throw ApiException.conflict("Cannot disable the current account or a super administrator");
            return assertManage(conn, actor, user).compose(ignored -> Sql.query(conn, """
                    UPDATE sys_user SET auth_version=auth_version+IF(enabled AND NOT ?,1,0),enabled=?,updated_by=? WHERE id=?
                    """, enabled, enabled, Sql.id(actor.id()), Sql.id(id)));
        }).compose(ignored -> find(conn, id, false)).compose(user -> expand(conn, user))).map(result -> {
            if (wasEnabled[0] && !enabled) publish(UserLifecycle.USER_DISABLED, id, dept[0], null);
            return result;
        });
    }

    public Future<JsonObject> reset(Actor actor, String id, String hash) {
        return SqlTransactions.write(pool, conn -> find(conn, id, true).compose(user -> assertManage(conn, actor, user))
                .compose(ignored -> setPassword(conn, actor, id, hash))
                .compose(ignored -> find(conn, id, false)).compose(row -> expand(conn, row)));
    }

    public Future<JsonObject> changePassword(Actor actor, String previousHash, String hash) {
        return SqlTransactions.write(pool, conn -> find(conn, actor.id(), true).compose(user -> {
            if (!previousHash.equals(user.getString("password_hash")))
                throw ApiException.conflict("Password changed concurrently");
            return setPassword(conn, actor, actor.id(), hash);
        }).compose(ignored -> find(conn, actor.id(), false)).map(row -> profileRow(row)));
    }

    private Future<Void> setPassword(SqlConnection conn, Actor actor, String id, String hash) {
        return Sql.query(conn, """
                UPDATE sys_user SET password_hash=?,pwd_reset_at=UTC_TIMESTAMP(3),
                auth_version=auth_version+1,updated_by=? WHERE id=?
                """, hash, Sql.id(actor.id()), Sql.id(id)).mapEmpty();
    }

    public Future<JsonObject> profile(Actor actor) { return find(pool, actor.id(), false).map(UserRepository::profileRow); }

    public Future<JsonObject> editProfile(Actor actor, WriteCommand command) {
        return SqlTransactions.write(pool, conn -> find(conn, actor.id(), true)
                .compose(ignored -> Sql.update(conn, "sys_user", actor.id(), command.json().put("updatedBy", actor.id())))
                .compose(ignored -> find(conn, actor.id(), false)).map(UserRepository::profileRow));
    }

    public record AvatarChange(String previousUrl, JsonObject profile) {}

    public Future<AvatarChange> setAvatar(Actor actor, String url) {
        return SqlTransactions.write(pool, conn -> find(conn, actor.id(), true).compose(before ->
                Sql.update(conn, "sys_user", actor.id(), new JsonObject().put("avatarUrl", url).put("updatedBy", actor.id()))
                        .compose(ignored -> find(conn, actor.id(), false))
                        .map(after -> new AvatarChange(before.getString("avatar_url"), profileRow(after)))));
    }

    private static JsonObject profileRow(Row row) { return Sql.pick(Sql.json(row, FIELDS), PROFILE); }
}
