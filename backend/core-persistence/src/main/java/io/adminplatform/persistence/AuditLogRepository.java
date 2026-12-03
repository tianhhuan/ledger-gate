package io.adminplatform.persistence;

import io.adminplatform.api.PageQuery;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

public final class AuditLogRepository {
    private static final String FIELDS = "id,actor_user_id,actor_username,module,action,target_type,target_id,summary,request_id,ip,user_agent,status,duration_ms,detail_json,created_at";
    private final Pool pool;

    public AuditLogRepository(Pool pool) { this.pool = pool; }

    public Future<Void> append(JsonObject event) {
        return Sql.insert(pool, "sys_audit_log", event).mapEmpty();
    }

    public Future<JsonObject> list(PageQuery page, String ownId) {
        var filter = new Sql.Filter().eq("actor_user_id", Sql.id(ownId == null ? (String) page.filter("actorUserId") : ownId))
                .eq("module", page.filter("module")).eq("status", page.filter("status"));
        filter.keyword(page.keyword(), ownId == null ? new String[]{"actor_username", "module", "action", "summary"}
                : new String[]{"module", "action", "summary"});
        if (page.filter("from") instanceof String start) filter.add("created_at>=?", time(start));
        if (page.filter("to") instanceof String end) filter.add("created_at<?", time(end));
        return Sql.page(pool, "sys_audit_log", filter, page, "-createdAt,-id", "createdAt,durationMs,id",
                row -> Sql.json(row, FIELDS));
    }

    private static LocalDateTime time(String value) {
        return LocalDateTime.ofInstant(Instant.parse(value), ZoneOffset.UTC);
    }
}
