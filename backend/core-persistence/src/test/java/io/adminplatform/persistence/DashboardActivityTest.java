package io.adminplatform.persistence;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowIterator;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

final class DashboardActivityTest {
    private static Actor actor(String id, boolean superAdmin, Set<String> permissions) {
        return new Actor(id, "user" + id, "1", superAdmin, "1", 10, false, Set.of("1"), Set.of(), Set.of("1"), Set.of(), permissions);
    }

    @Test void resolvesDefaultAndRejectsInvalidTimeZone() {
        assertEquals(ZoneId.of("UTC"), DashboardRepository.resolveZone(null));
        assertEquals(ZoneId.of("Asia/Shanghai"), DashboardRepository.resolveZone("Asia/Shanghai"));
        assertEquals(ZoneId.of("America/New_York"), DashboardRepository.resolveZone(" America/New_York "));
        var invalid = assertThrows(ApiException.class, () -> DashboardRepository.resolveZone("Mars/Olympus"));
        assertEquals(400, invalid.status());
        assertEquals("tz", invalid.field());
        var blank = assertThrows(ApiException.class, () -> DashboardRepository.resolveZone("   "));
        assertEquals(400, blank.status());
        assertEquals("tz", blank.field());
    }

    @Test void computesCrossDayCrossMonthAndLeapYearIntervals() {
        var shanghai = DashboardRepository.ActivityWindow.of(
                ZoneId.of("Asia/Shanghai"),
                Instant.parse("2026-01-01T16:30:00Z")
        );
        assertEquals(List.of(
                LocalDate.of(2025, 12, 27),
                LocalDate.of(2025, 12, 28),
                LocalDate.of(2025, 12, 29),
                LocalDate.of(2025, 12, 30),
                LocalDate.of(2025, 12, 31),
                LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 1, 2)
        ), shanghai.dates());
        assertEquals(LocalDateTime.of(2025, 12, 26, 16, 0), shanghai.utcBoundaries().getFirst());
        assertEquals(LocalDateTime.of(2026, 1, 2, 16, 0), shanghai.utcBoundaries().getLast());

        var leap = DashboardRepository.ActivityWindow.of(
                ZoneId.of("UTC"),
                Instant.parse("2024-03-02T10:00:00Z")
        );
        assertEquals(List.of(
                LocalDate.of(2024, 2, 25),
                LocalDate.of(2024, 2, 26),
                LocalDate.of(2024, 2, 27),
                LocalDate.of(2024, 2, 28),
                LocalDate.of(2024, 2, 29),
                LocalDate.of(2024, 3, 1),
                LocalDate.of(2024, 3, 2)
        ), leap.dates());
    }

    @Test void handlesDstSpringForwardAndFallBackHalfOpenIntervals() {
        var springForward = DashboardRepository.ActivityWindow.of(
                ZoneId.of("America/New_York"),
                Instant.parse("2026-03-09T12:00:00Z")
        );
        int springIndex = springForward.dates().indexOf(LocalDate.of(2026, 3, 8));
        assertTrue(springIndex >= 0);
        assertEquals(LocalDateTime.of(2026, 3, 8, 5, 0), springForward.utcBoundaries().get(springIndex));
        assertEquals(LocalDateTime.of(2026, 3, 9, 4, 0), springForward.utcBoundaries().get(springIndex + 1));

        var fallBack = DashboardRepository.ActivityWindow.of(
                ZoneId.of("America/New_York"),
                Instant.parse("2026-11-02T12:00:00Z")
        );
        int fallIndex = fallBack.dates().indexOf(LocalDate.of(2026, 11, 1));
        assertTrue(fallIndex >= 0);
        assertEquals(LocalDateTime.of(2026, 11, 1, 4, 0), fallBack.utcBoundaries().get(fallIndex));
        assertEquals(LocalDateTime.of(2026, 11, 2, 5, 0), fallBack.utcBoundaries().get(fallIndex + 1));
    }

    @Test void enforcesAuditReadPermissionBoundaryInSqlAndResults() {
        var repo = new DashboardRepository(null);
        var admin = actor("1", false, Set.of("sys:audit:read"));
        var regular = actor("42", false, Set.of("sys:dashboard:read"));

        assertFalse(DashboardRepository.bucketSql(false).contains("actor_user_id"));
        assertFalse(DashboardRepository.recentSql(false).contains("actor_user_id"));
        assertTrue(DashboardRepository.bucketSql(true).contains("actor_user_id=?"));
        assertTrue(DashboardRepository.recentSql(true).contains("WHERE actor_user_id=?"));
        assertArrayEquals(new Object[]{new BigDecimal("42")}, DashboardRepository.recentArgs(regular, true));
        assertArrayEquals(new Object[0], DashboardRepository.recentArgs(admin, false));

        var now = Instant.parse("2026-03-09T12:00:00Z");
        var emptyClient = fakeClient(List.of());
        JsonObject empty = repo.activity(emptyClient, regular, ZoneId.of("UTC"), now).result();
        assertEquals("UTC", empty.getString("timeZone"));
        assertEquals(7, empty.getJsonArray("buckets").size());
        for (int i = 0; i < 7; i++) {
            assertEquals(0L, empty.getJsonArray("buckets").getJsonObject(i).getLong("count"));
        }
        assertEquals(0, empty.getJsonArray("recent").size());

        List<AuditRow> rows = List.of(
                // Right before DST spring-forward midnight in New York (2026-03-07 23:59:59.999 EST)
                new AuditRow(1L, 42L, "user42", "old-ny-day", LocalDateTime.of(2026, 3, 8, 4, 59, 59, 999_000_000)),
                // Exactly at DST spring-forward midnight in New York (2026-03-08 00:00:00.000 EST)
                new AuditRow(2L, 42L, "user42", "ny-dst-start", LocalDateTime.of(2026, 3, 8, 5, 0, 0)),
                // Another user's actions that must NOT leak to user42
                new AuditRow(3L, 99L, "other99", "other-user-1", LocalDateTime.of(2026, 3, 8, 12, 0, 0)),
                new AuditRow(4L, 99L, "other99", "other-user-2", LocalDateTime.of(2026, 3, 9, 1, 0, 0)),
                // Older than 7 days (still eligible for recent if fewer than 5 newer, but excluded from buckets)
                new AuditRow(5L, 42L, "user42", "outside-7d", LocalDateTime.of(2026, 2, 20, 10, 0, 0)),
                new AuditRow(6L, 42L, "user42", "ny-today-1", LocalDateTime.of(2026, 3, 9, 4, 0, 0)),
                new AuditRow(7L, 42L, "user42", "ny-today-2", LocalDateTime.of(2026, 3, 9, 5, 0, 0)),
                new AuditRow(8L, 42L, "user42", "ny-today-3", LocalDateTime.of(2026, 3, 9, 6, 0, 0))
        );
        var client = fakeClient(rows);

        JsonObject regularActivity = repo.activity(client, regular, ZoneId.of("America/New_York"), now).result();
        assertEquals("America/New_York", regularActivity.getString("timeZone"));
        assertEquals(Map.of(
                "2026-03-07", 1L,
                "2026-03-08", 1L,
                "2026-03-09", 3L
        ), nonZeroBuckets(regularActivity.getJsonArray("buckets")));
        assertEquals(List.of("8", "7", "6", "2", "1"), recentIds(regularActivity.getJsonArray("recent")));

        JsonObject adminActivity = repo.activity(client, admin, ZoneId.of("America/New_York"), now).result();
        assertEquals(Map.of(
                "2026-03-07", 1L,
                "2026-03-08", 3L,
                "2026-03-09", 3L
        ), nonZeroBuckets(adminActivity.getJsonArray("buckets")));
        assertEquals(List.of("8", "7", "6", "4", "3"), recentIds(adminActivity.getJsonArray("recent")));
    }

    private static Map<String, Long> nonZeroBuckets(JsonArray buckets) {
        var result = new HashMap<String, Long>();
        for (int i = 0; i < buckets.size(); i++) {
            var item = buckets.getJsonObject(i);
            long count = item.getLong("count");
            if (count > 0) result.put(item.getString("date"), count);
        }
        return result;
    }

    private static List<String> recentIds(JsonArray recent) {
        var ids = new ArrayList<String>(recent.size());
        for (int i = 0; i < recent.size(); i++) ids.add(recent.getJsonObject(i).getString("id"));
        return ids;
    }

    private record AuditRow(long id, long actorUserId, String actorUsername, String summary, LocalDateTime createdAt) {}

    private static SqlClient fakeClient(List<AuditRow> rows) {
        return (SqlClient) Proxy.newProxyInstance(
                DashboardActivityTest.class.getClassLoader(),
                new Class<?>[]{SqlClient.class},
                (proxy, method, args) -> {
                    if ("preparedQuery".equals(method.getName())) {
                        String sql = (String) args[0];
                        return fakePreparedQuery(sql, rows);
                    }
                    throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    @SuppressWarnings("unchecked")
    private static PreparedQuery<RowSet<Row>> fakePreparedQuery(String sql, List<AuditRow> rows) {
        return (PreparedQuery<RowSet<Row>>) Proxy.newProxyInstance(
                DashboardActivityTest.class.getClassLoader(),
                new Class<?>[]{PreparedQuery.class},
                (proxy, method, args) -> {
                    if ("execute".equals(method.getName())) {
                        Tuple tuple = (Tuple) args[0];
                        if (sql.startsWith("SELECT COALESCE")) {
                            return Future.succeededFuture(evalBuckets(sql, tuple, rows));
                        }
                        return Future.succeededFuture(evalRecent(sql, tuple, rows));
                    }
                    throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    private static RowSet<Row> evalBuckets(String sql, Tuple tuple, List<AuditRow> rows) {
        boolean scoped = sql.contains("actor_user_id=?");
        long actorFilter = scoped ? ((Number) tuple.getValue(16)).longValue() : -1L;
        var map = new HashMap<String, Object>();
        for (int i = 0; i < 7; i++) {
            LocalDateTime start = (LocalDateTime) tuple.getValue(i * 2);
            LocalDateTime end = (LocalDateTime) tuple.getValue(i * 2 + 1);
            long count = rows.stream()
                    .filter(r -> !scoped || r.actorUserId() == actorFilter)
                    .filter(r -> !r.createdAt().isBefore(start) && r.createdAt().isBefore(end))
                    .count();
            map.put("b" + i, count);
        }
        return rowSet(List.of(rowProxy(map)));
    }

    private static RowSet<Row> evalRecent(String sql, Tuple tuple, List<AuditRow> rows) {
        boolean scoped = sql.contains("actor_user_id=?");
        long actorFilter = scoped ? ((Number) tuple.getValue(0)).longValue() : -1L;
        List<Row> selected = rows.stream()
                .filter(r -> !scoped || r.actorUserId() == actorFilter)
                .sorted(Comparator.comparing(AuditRow::createdAt).reversed().thenComparing(AuditRow::id, Comparator.reverseOrder()))
                .limit(5)
                .map(r -> {
                    var map = new HashMap<String, Object>();
                    map.put("id", r.id());
                    map.put("actor_user_id", r.actorUserId());
                    map.put("actor_username", r.actorUsername());
                    map.put("module", "users");
                    map.put("action", "createUser");
                    map.put("target_type", "user");
                    map.put("target_id", "1");
                    map.put("summary", r.summary());
                    map.put("request_id", "req-" + r.id());
                    map.put("ip", "127.0.0.1");
                    map.put("user_agent", "junit");
                    map.put("status", "SUCCESS");
                    map.put("duration_ms", 5L);
                    map.put("detail_json", null);
                    map.put("created_at", r.createdAt());
                    return rowProxy(map);
                })
                .toList();
        return rowSet(selected);
    }

    private static Row rowProxy(Map<String, Object> values) {
        return (Row) Proxy.newProxyInstance(
                DashboardActivityTest.class.getClassLoader(),
                new Class<?>[]{Row.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getValue" -> values.get(args[0]);
                    case "getLong" -> {
                        Object v = values.get(args[0]);
                        yield v == null ? null : ((Number) v).longValue();
                    }
                    case "getBoolean" -> Boolean.TRUE.equals(values.get(args[0]));
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    @SuppressWarnings("unchecked")
    private static RowSet<Row> rowSet(List<Row> rows) {
        return (RowSet<Row>) Proxy.newProxyInstance(
                DashboardActivityTest.class.getClassLoader(),
                new Class<?>[]{RowSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "size" -> rows.size();
                    case "iterator" -> rowIterator(rows);
                    case "forEach" -> {
                        rows.forEach((java.util.function.Consumer<? super Row>) args[0]);
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    @SuppressWarnings("unchecked")
    private static RowIterator<Row> rowIterator(List<Row> rows) {
        var it = rows.iterator();
        return (RowIterator<Row>) Proxy.newProxyInstance(
                DashboardActivityTest.class.getClassLoader(),
                new Class<?>[]{RowIterator.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hasNext" -> it.hasNext();
                    case "next" -> it.next();
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }
}
