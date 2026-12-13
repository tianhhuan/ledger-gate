package io.adminplatform.persistence;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.PageQuery;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Query;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowIterator;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class RoleRepositoryTest {
    private static final LocalDateTime TS = LocalDateTime.of(2026, 1, 1, 0, 0);

    @Test
    void listBatchLoadsAssociationsInFourBusinessQueriesAndPreservesOrderAndFields() {
        var db = new FakeRoleDb();
        db.addRole(1L, "SUPER_ADMIN", "Super Admin", 0L, "ALL", List.of(), List.of(10L, 20L));
        db.addRole(2L, "DEPT_MGR", "Dept Manager", 10L, "DEPT", List.of(), List.of(10L));
        db.addRole(3L, "CUSTOM_ROLE", "Custom Role", 20L, "CUSTOM", List.of(300L, 100L), List.of(30L, 10L));
        db.addRole(4L, "EMPTY_ROLE", "Empty Role", 30L, "SELF", List.of(), List.of());

        var repo = new RoleRepository(db.pool());
        JsonObject page = await(repo.list(superAdmin(), new PageQuery(1, 10, null, null, Map.of())));

        assertEquals(4L, page.getLong("total"));
        assertEquals(1L, page.getLong("page"));
        assertEquals(10, page.getInteger("pageSize"));

        JsonArray items = page.getJsonArray("items");
        assertEquals(4, items.size());

        JsonObject custom = items.getJsonObject(2);
        assertEquals("3", custom.getString("id"));
        assertEquals("CUSTOM_ROLE", custom.getString("code"));
        assertEquals(20L, custom.getLong("level"));
        assertEquals("CUSTOM", custom.getString("dataScope"));
        assertEquals(List.of("100", "300"), custom.getJsonArray("deptIds").getList());
        assertEquals(List.of("10", "30"), custom.getJsonArray("menuIds").getList());

        JsonObject empty = items.getJsonObject(3);
        assertEquals("4", empty.getString("id"));
        assertEquals(List.of(), empty.getJsonArray("deptIds").getList());
        assertEquals(List.of(), empty.getJsonArray("menuIds").getList());

        List<RecordedSql> business = db.businessQueries();
        assertEquals(4, business.size(), () -> "Expected 4 business SQLs, got: " + business);
        assertTrue(business.get(0).sql().startsWith("SELECT COUNT(*)"));
        assertTrue(business.get(1).sql().startsWith("SELECT * FROM sys_role"));
        assertTrue(business.get(2).sql().contains("FROM sys_role_dept"));
        assertTrue(business.get(2).sql().contains("IN (?,?,?,?)"));
        assertTrue(business.get(3).sql().contains("FROM sys_role_menu"));
        assertTrue(business.get(3).sql().contains("IN (?,?,?,?)"));
        assertTrue(db.committed());
        assertFalse(db.rolledBack());
    }

    @Test
    void listSkipsAssociationSqlOnEmptyResultsAndOutOfRangePage() {
        var db = new FakeRoleDb();
        db.addRole(1L, "ADMIN", "Admin", 10L, "ALL", List.of(), List.of(10L));
        var repo = new RoleRepository(db.pool());

        JsonObject noMatch = await(repo.list(superAdmin(), new PageQuery(1, 20, "NONEXISTENT", null, Map.of())));
        assertEquals(0L, noMatch.getLong("total"));
        assertEquals(0, noMatch.getJsonArray("items").size());
        assertEquals(2, db.businessQueries().size());
        assertEquals(0, db.associationQueries().size());

        db.clearQueries();
        JsonObject outOfRange = await(repo.list(superAdmin(), new PageQuery(5, 20, null, null, Map.of())));
        assertEquals(1L, outOfRange.getLong("total"));
        assertEquals(0, outOfRange.getJsonArray("items").size());
        assertEquals(2, db.businessQueries().size());
        assertEquals(0, db.associationQueries().size());
    }

    @Test
    void optionsPreservesCanManageAcrossHierarchyMenusAndCustomDepts() {
        var db = new FakeRoleDb();
        db.addRole(1L, "SUPER_ADMIN", "Super", 0L, "ALL", List.of(), List.of(1L, 2L, 3L));
        db.addRole(2L, "PEER", "Peer", 10L, "SELF", List.of(), List.of(1L));
        db.addRole(3L, "ALL_SCOPE", "All Scope", 20L, "ALL", List.of(), List.of(1L));
        db.addRole(4L, "DEPT_SCOPE", "Dept Scope", 20L, "DEPT", List.of(), List.of(1L));
        db.addRole(5L, "EXTRA_MENU", "Extra Menu", 20L, "SELF", List.of(), List.of(1L, 99L));
        db.addRole(6L, "CUSTOM_OK", "Custom OK", 20L, "CUSTOM", List.of(200L, 100L), List.of(1L, 2L));
        db.addRole(7L, "CUSTOM_EXTRA_DEPT", "Custom Extra", 20L, "CUSTOM", List.of(100L, 999L), List.of(1L));
        db.addRole(8L, "SELF_EMPTY", "Self Empty", 30L, "SELF", List.of(), List.of());

        var repo = new RoleRepository(db.pool());

        Actor restrictedOperator = new Actor("10", "op", "100", false, "v1", 10L, false,
                Set.of("100", "200"), Set.of("100", "200"), Set.of("2"), Set.of("1", "2"), Set.of());
        JsonArray restrictedOptions = await(repo.options(restrictedOperator));
        assertEquals(List.of("CUSTOM_OK", "SELF_EMPTY"),
                restrictedOptions.stream().map(JsonObject.class::cast).map(o -> o.getString("code")).toList());

        Actor superOptionsActor = superAdmin();
        JsonArray superOptions = await(repo.options(superOptionsActor));
        assertEquals(8, superOptions.size());
        assertEquals(Set.of("id", "code", "name"), superOptions.getJsonObject(0).fieldNames());
    }

    @Test
    void optionsBatchesLargeRoleSetSequentiallyWithBoundedInClauses() {
        var db = new FakeRoleDb();
        int totalRoles = RoleRepository.EXPAND_BATCH_SIZE * 2 + 50;
        for (long i = 1; i <= totalRoles; i++) {
            boolean allowedCustom = i % 2 == 0;
            db.addRole(i, "ROLE_" + i, "Role " + i, 10L + i, "CUSTOM",
                    allowedCustom ? List.of(100L) : List.of(100L, 999L), List.of(1L));
        }

        var repo = new RoleRepository(db.pool());
        Actor operator = new Actor("10", "op", "100", false, "v1", 5L, false,
                Set.of("100"), Set.of("100"), Set.of(), Set.of("1"), Set.of());

        JsonArray options = await(repo.options(operator));
        assertEquals(totalRoles / 2, options.size());
        assertTrue(options.stream().map(JsonObject.class::cast).allMatch(o -> Long.parseLong(o.getString("id")) % 2 == 0));

        List<RecordedSql> associations = db.associationQueries();
        assertEquals(6, associations.size());
        for (RecordedSql query : associations) {
            assertTrue(query.args().size() <= RoleRepository.EXPAND_BATCH_SIZE,
                    "Batch size exceeded limit: " + query.args().size());
        }
        assertEquals(1, db.maxConcurrentQueries(), "Queries on transaction connection must stay sequential");
    }

    @Test
    void getChecksAuthorizationAndReturnsExpandedRole() {
        var db = new FakeRoleDb();
        db.addRole(1L, "CUSTOM_ROLE", "Custom", 20L, "CUSTOM", List.of(20L, 10L), List.of(2L, 1L));
        var repo = new RoleRepository(db.pool());

        Actor allowed = new Actor("10", "op", "10", false, "v1", 10L, false,
                Set.of("10", "20"), Set.of("10", "20"), Set.of(), Set.of("1", "2"), Set.of());
        JsonObject role = await(repo.get(allowed, "1"));
        assertEquals(List.of("10", "20"), role.getJsonArray("deptIds").getList());
        assertEquals(List.of("1", "2"), role.getJsonArray("menuIds").getList());

        Actor missingDept = new Actor("11", "op2", "10", false, "v1", 10L, false,
                Set.of("10"), Set.of("10"), Set.of(), Set.of("1", "2"), Set.of());
        ApiException denied = assertThrows(ApiException.class, () -> await(repo.get(missingDept, "1")));
        assertEquals(403, denied.status());
    }

    private static Actor superAdmin() {
        return new Actor("1", "admin", "1", true, "v1", 0L, true, Set.of(), Set.of(), Set.of("1"), Set.of(), Set.of());
    }

    private static <T> T await(Future<T> future) {
        if (future.failed()) {
            if (future.cause() instanceof RuntimeException runtime) throw runtime;
            throw new AssertionError(future.cause());
        }
        assertTrue(future.succeeded());
        return future.result();
    }

    private record RecordedSql(String sql, List<Object> args) {}

    private static final class FakeRoleDb {
        private final List<Map<String, Object>> roles = new ArrayList<>();
        private final List<long[]> roleDepts = new ArrayList<>();
        private final List<long[]> roleMenus = new ArrayList<>();
        private final List<RecordedSql> executed = new ArrayList<>();
        private final AtomicInteger inFlight = new AtomicInteger();
        private final AtomicInteger maxInFlight = new AtomicInteger();
        private boolean committed;
        private boolean rolledBack;

        void addRole(long id, String code, String name, long level, String dataScope, List<Long> deptIds, List<Long> menuIds) {
            var row = new LinkedHashMap<String, Object>();
            row.put("id", BigDecimal.valueOf(id));
            row.put("code", code);
            row.put("name", name);
            row.put("level", level);
            row.put("data_scope", dataScope);
            row.put("description", null);
            row.put("created_at", TS);
            row.put("updated_at", TS);
            row.put("created_by", BigDecimal.ONE);
            row.put("updated_by", BigDecimal.ONE);
            roles.add(row);
            for (long deptId : deptIds) roleDepts.add(new long[]{id, deptId});
            for (long menuId : menuIds) roleMenus.add(new long[]{id, menuId});
        }

        void clearQueries() {
            executed.clear();
            committed = false;
            rolledBack = false;
        }

        List<RecordedSql> businessQueries() {
            return executed.stream()
                    .filter(q -> !q.sql().startsWith("SET TRANSACTION ISOLATION LEVEL"))
                    .toList();
        }

        List<RecordedSql> associationQueries() {
            return executed.stream()
                    .filter(q -> q.sql().contains("sys_role_dept") || q.sql().contains("sys_role_menu"))
                    .toList();
        }

        int maxConcurrentQueries() { return maxInFlight.get(); }
        boolean committed() { return committed; }
        boolean rolledBack() { return rolledBack; }

        Pool pool() {
            Transaction tx = (Transaction) Proxy.newProxyInstance(Transaction.class.getClassLoader(),
                    new Class<?>[]{Transaction.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "commit" -> { committed = true; yield Future.succeededFuture(); }
                        case "rollback" -> { rolledBack = true; yield Future.succeededFuture(); }
                        default -> throw new UnsupportedOperationException(method.getName());
                    });

            SqlConnection conn = (SqlConnection) Proxy.newProxyInstance(SqlConnection.class.getClassLoader(),
                    new Class<?>[]{SqlConnection.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "query" -> simpleQuery((String) args[0]);
                        case "preparedQuery" -> preparedQuery((String) args[0]);
                        case "begin" -> Future.succeededFuture(tx);
                        default -> throw new UnsupportedOperationException(method.getName());
                    });

            return (Pool) Proxy.newProxyInstance(Pool.class.getClassLoader(),
                    new Class<?>[]{Pool.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "withConnection" -> {
                            @SuppressWarnings("unchecked")
                            var work = (Function<SqlConnection, Future<Object>>) args[0];
                            yield work.apply(conn);
                        }
                        case "preparedQuery" -> preparedQuery((String) args[0]);
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }

        private Query<RowSet<Row>> simpleQuery(String sql) {
            return (Query<RowSet<Row>>) Proxy.newProxyInstance(Query.class.getClassLoader(),
                    new Class<?>[]{Query.class}, (proxy, method, args) -> {
                        if ("execute".equals(method.getName())) return runSql(sql, List.of());
                        throw new UnsupportedOperationException(method.getName());
                    });
        }

        private PreparedQuery<RowSet<Row>> preparedQuery(String sql) {
            return (PreparedQuery<RowSet<Row>>) Proxy.newProxyInstance(PreparedQuery.class.getClassLoader(),
                    new Class<?>[]{PreparedQuery.class}, (proxy, method, args) -> {
                        if ("execute".equals(method.getName())) {
                            Tuple tuple = (Tuple) args[0];
                            var params = new ArrayList<Object>(tuple.size());
                            for (int i = 0; i < tuple.size(); i++) params.add(tuple.getValue(i));
                            return runSql(sql, params);
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });
        }

        private Future<RowSet<Row>> runSql(String sql, List<Object> params) {
            int active = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(active, Math::max);
            try {
                executed.add(new RecordedSql(sql, List.copyOf(params)));
                if (sql.startsWith("SET TRANSACTION ISOLATION LEVEL")) return Future.succeededFuture(rowSet(List.of()));
                if (sql.startsWith("SELECT COUNT(*) AS total FROM sys_role")) {
                    List<Map<String, Object>> filtered = filterRoles(sql, params);
                    return Future.succeededFuture(rowSet(List.of(Map.of("total", (long) filtered.size()))));
                }
                if (sql.startsWith("SELECT * FROM sys_role WHERE id=?")) {
                    long target = ((BigDecimal) params.getFirst()).longValue();
                    var found = roles.stream().filter(r -> ((BigDecimal) r.get("id")).longValue() == target).toList();
                    return Future.succeededFuture(rowSet(found));
                }
                if (sql.startsWith("SELECT * FROM sys_role")) {
                    int filterParamCount = sql.contains("LIMIT ? OFFSET ?") ? params.size() - 2 : params.size();
                    List<Map<String, Object>> matched = new ArrayList<>(filterRoles(sql, params.subList(0, filterParamCount)));
                    matched.sort(Comparator.<Map<String, Object>>comparingLong(r -> (Long) r.get("level"))
                            .thenComparingLong(r -> ((BigDecimal) r.get("id")).longValue()));
                    if (sql.contains("LIMIT ? OFFSET ?")) {
                        int limit = ((Number) params.get(params.size() - 2)).intValue();
                        int offset = ((Number) params.get(params.size() - 1)).intValue();
                        int start = Math.min(offset, matched.size());
                        matched = matched.subList(start, Math.min(start + limit, matched.size()));
                    }
                    return Future.succeededFuture(rowSet(matched));
                }
                if (sql.contains("FROM sys_role_dept")) {
                    return Future.succeededFuture(rowSet(selectLinks(roleDepts, "dept_id", params)));
                }
                if (sql.contains("FROM sys_role_menu")) {
                    return Future.succeededFuture(rowSet(selectLinks(roleMenus, "menu_id", params)));
                }
                throw new UnsupportedOperationException("Unexpected SQL: " + sql);
            } finally {
                inFlight.decrementAndGet();
            }
        }

        private List<Map<String, Object>> filterRoles(String sql, List<Object> params) {
            return roles.stream().filter(role -> {
                int idx = 0;
                if (sql.contains("LIKE ?")) {
                    String pattern = ((String) params.get(idx)).replace("%", "").toLowerCase();
                    idx += 2;
                    String code = ((String) role.get("code")).toLowerCase();
                    String name = ((String) role.get("name")).toLowerCase();
                    if (!code.contains(pattern) && !name.contains(pattern)) return false;
                }
                if (sql.contains("data_scope=?")) {
                    if (!role.get("data_scope").equals(params.get(idx++))) return false;
                }
                if (sql.contains("level>?")) {
                    long minLevel = ((Number) params.get(idx)).longValue();
                    if ((Long) role.get("level") <= minLevel) return false;
                }
                return true;
            }).toList();
        }

        private static List<Map<String, Object>> selectLinks(List<long[]> source, String col, List<Object> params) {
            Set<Long> roleIds = params.stream().map(v -> ((BigDecimal) v).longValue()).collect(java.util.stream.Collectors.toSet());
            return source.stream()
                    .filter(pair -> roleIds.contains(pair[0]))
                    .sorted(Comparator.<long[]>comparingLong(p -> p[0]).thenComparingLong(p -> p[1]))
                    .map(pair -> Map.<String, Object>of("role_id", BigDecimal.valueOf(pair[0]), col, BigDecimal.valueOf(pair[1])))
                    .toList();
        }

        private static RowSet<Row> rowSet(List<Map<String, Object>> data) {
            List<Row> wrapped = data.stream().map(FakeRoleDb::row).toList();
            return (RowSet<Row>) Proxy.newProxyInstance(RowSet.class.getClassLoader(),
                    new Class<?>[]{RowSet.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "size" -> wrapped.size();
                        case "iterator" -> rowIterator(wrapped);
                        case "forEach" -> {
                            @SuppressWarnings("unchecked")
                            var action = (java.util.function.Consumer<Row>) args[0];
                            wrapped.forEach(action);
                            yield null;
                        }
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }

        private static RowIterator<Row> rowIterator(List<Row> rows) {
            var delegate = rows.iterator();
            return (RowIterator<Row>) Proxy.newProxyInstance(RowIterator.class.getClassLoader(),
                    new Class<?>[]{RowIterator.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "hasNext" -> delegate.hasNext();
                        case "next" -> delegate.next();
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }

        private static Row row(Map<String, Object> values) {
            return (Row) Proxy.newProxyInstance(Row.class.getClassLoader(),
                    new Class<?>[]{Row.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getValue" -> values.get((String) args[0]);
                        case "getLong" -> ((Number) values.get((String) args[0])).longValue();
                        case "getBoolean" -> values.get((String) args[0]);
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }
    }
}
