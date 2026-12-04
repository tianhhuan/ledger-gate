package io.adminplatform.persistence;

import io.vertx.core.Future;
import io.vertx.mysqlclient.MySQLException;
import io.vertx.sqlclient.Pool;

public final class SchemaBaseline {
    private final Pool pool;

    public SchemaBaseline(Pool pool) { this.pool = pool; }

    public Future<Void> verify() {
        return pool.query("SELECT DISTINCT version FROM schema_migrations WHERE version IN ('V001','V002','V011')")
                .execute().recover(failure -> {
                    if (failure instanceof MySQLException mysql && mysql.getErrorCode() == 1146)
                        return Future.failedFuture("schema_migrations is missing; apply migrations through V011");
                    return Future.failedFuture(failure);
                }).compose(rows -> {
                    var versions = Sql.map(rows, row -> row.getString("version"));
                    if (!versions.containsAll(java.util.List.of("V001", "V002")))
                        return Future.failedFuture("MySQL schema baseline is below V002; apply V001 and V002");
                    if (!versions.contains("V011"))
                        return Future.failedFuture("MySQL schema baseline is below V011; apply V011");
                    return Future.succeededFuture();
                });
    }
}
