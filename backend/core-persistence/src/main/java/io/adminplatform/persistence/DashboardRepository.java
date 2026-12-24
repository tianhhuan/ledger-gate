package io.adminplatform.persistence;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.runtime.Utc;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlClient;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

public final class DashboardRepository {
    private static final ZoneId DEFAULT_ZONE = ZoneId.of("UTC");
    private final Pool pool;

    public DashboardRepository(Pool pool) { this.pool = pool; }

    public Future<JsonObject> summary(Actor actor) {
        var roles = new Sql.Filter();
        if (!actor.allDepartments()) roles.ids("id", actor.roleIds());
        var userScope = UserRepository.scope(actor);
        String userSql = "SELECT COUNT(*) AS user_count, COALESCE(SUM(CASE WHEN enabled THEN 1 ELSE 0 END), 0) AS enabled_user_count FROM sys_user"
                + userScope.where();
        return SqlTransactions.readOnly(pool, conn -> Sql.one(conn, userSql, userScope.args())
                .compose(userRow -> Sql.count(conn, "sys_dept", DeptRepository.scope(actor))
                        .compose(depts -> Sql.count(conn, "sys_role", roles).map(roleCount -> new JsonObject()
                                .put("userCount", userRow.getLong("user_count"))
                                .put("enabledUserCount", ((Number) userRow.getValue("enabled_user_count")).longValue())
                                .put("deptCount", depts).put("roleCount", roleCount).put("generatedAt", Utc.now())))));
    }

    public Future<JsonObject> activity(Actor actor, String timeZone) {
        return activity(actor, resolveZone(timeZone), Instant.now());
    }

    Future<JsonObject> activity(Actor actor, ZoneId zone, Instant now) {
        return SqlTransactions.readOnly(pool, conn -> activity(conn, actor, zone, now));
    }

    Future<JsonObject> activity(SqlClient conn, Actor actor, ZoneId zone, Instant now) {
        boolean scopedToActor = !actor.permits("sys:audit:read");
        var window = ActivityWindow.of(zone, now);
        return Sql.one(conn, bucketSql(scopedToActor), bucketArgs(window, actor, scopedToActor))
                .compose(bucketRow -> Sql.query(conn, recentSql(scopedToActor), recentArgs(actor, scopedToActor))
                        .map(recentRows -> {
                            var buckets = new JsonArray();
                            for (int i = 0; i < 7; i++) {
                                long count = bucketRow == null ? 0L : ((Number) bucketRow.getValue("b" + i)).longValue();
                                buckets.add(new JsonObject()
                                        .put("date", window.dates().get(i).toString())
                                        .put("count", count));
                            }
                            var recent = new JsonArray(Sql.map(recentRows, AuditLogRepository::fromRow));
                            return new JsonObject()
                                    .put("timeZone", zone.getId())
                                    .put("buckets", buckets)
                                    .put("recent", recent)
                                    .put("generatedAt", Utc.format(now));
                        }));
    }

    static ZoneId resolveZone(String timeZone) {
        if (timeZone == null) return DEFAULT_ZONE;
        try {
            return ZoneId.of(timeZone.strip());
        } catch (DateTimeException invalid) {
            throw ApiException.invalid("tz", "Invalid IANA time zone");
        }
    }

    static String bucketSql(boolean scopedToActor) {
        var select = new StringBuilder("SELECT ");
        for (int i = 0; i < 7; i++) {
            if (i > 0) select.append(", ");
            select.append("COALESCE(SUM(CASE WHEN created_at>=? AND created_at<? THEN 1 ELSE 0 END), 0) AS b").append(i);
        }
        select.append(" FROM sys_audit_log WHERE created_at>=? AND created_at<?");
        if (scopedToActor) select.append(" AND actor_user_id=?");
        return select.toString();
    }

    static Object[] bucketArgs(ActivityWindow window, Actor actor, boolean scopedToActor) {
        var args = new ArrayList<Object>(17);
        for (int i = 0; i < 7; i++) {
            args.add(window.utcBoundaries().get(i));
            args.add(window.utcBoundaries().get(i + 1));
        }
        args.add(window.utcBoundaries().getFirst());
        args.add(window.utcBoundaries().getLast());
        if (scopedToActor) args.add(Sql.id(actor.id()));
        return args.toArray();
    }

    static String recentSql(boolean scopedToActor) {
        return "SELECT * FROM sys_audit_log"
                + (scopedToActor ? " WHERE actor_user_id=?" : "")
                + " ORDER BY created_at DESC, id DESC LIMIT 5";
    }

    static Object[] recentArgs(Actor actor, boolean scopedToActor) {
        return scopedToActor ? new Object[]{Sql.id(actor.id())} : new Object[0];
    }

    record ActivityWindow(ZoneId zone, List<LocalDate> dates, List<LocalDateTime> utcBoundaries) {
        static ActivityWindow of(ZoneId zone, Instant now) {
            LocalDate today = now.atZone(zone).toLocalDate();
            LocalDate startDay = today.minusDays(6);
            var dates = new ArrayList<LocalDate>(7);
            var boundaries = new ArrayList<LocalDateTime>(8);
            for (int i = 0; i < 7; i++) {
                LocalDate day = startDay.plusDays(i);
                dates.add(day);
                boundaries.add(LocalDateTime.ofInstant(day.atStartOfDay(zone).toInstant(), ZoneOffset.UTC));
            }
            boundaries.add(LocalDateTime.ofInstant(today.plusDays(1).atStartOfDay(zone).toInstant(), ZoneOffset.UTC));
            return new ActivityWindow(zone, List.copyOf(dates), List.copyOf(boundaries));
        }
    }
}
