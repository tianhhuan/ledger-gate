package io.adminplatform.persistence;

import io.vertx.core.Future;
import io.vertx.mysqlclient.MySQLException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import java.util.List;

public final class SchemaBaseline {
    private static final List<String> REQUIRED_VERSIONS = List.of("V001", "V002", "V012", "V013", "V014");
    private static final String QUERY_WITH_MODULE =
            "SELECT DISTINCT version FROM schema_migrations WHERE module = 'legacy' AND version IN ('V001','V002','V012','V013','V014')";
    private static final String QUERY_LEGACY =
            "SELECT DISTINCT version FROM schema_migrations WHERE version IN ('V001','V002','V012','V013','V014')";

    private final Pool pool;

    public SchemaBaseline(Pool pool) { this.pool = pool; }

    public Future<Void> verify() {
        return queryVersions().recover(failure -> {
            if (failure instanceof MySQLException mysql && mysql.getErrorCode() == 1146)
                return Future.failedFuture("schema_migrations is missing; apply core migrations through V014");
            return Future.failedFuture(failure);
        }).compose(rows -> {
            var versions = Sql.map(rows, row -> row.getString("version"));
            if (!versions.containsAll(List.of("V001", "V002")))
                return Future.failedFuture("MySQL schema baseline is below V002; apply V001 and V002");
            List<String> missing = REQUIRED_VERSIONS.stream().filter(version -> !versions.contains(version)).toList();
            if (!missing.isEmpty())
                return Future.failedFuture("MySQL schema baseline is missing core migrations: " + String.join(", ", missing));
            return Future.succeededFuture();
        });
    }

    private Future<RowSet<Row>> queryVersions() {
        return pool.query(QUERY_WITH_MODULE).execute().recover(failure -> {
            if (failure instanceof MySQLException mysql && mysql.getErrorCode() == 1054) {
                return pool.query(QUERY_LEGACY).execute();
            }
            return Future.failedFuture(failure);
        });
    }
}
