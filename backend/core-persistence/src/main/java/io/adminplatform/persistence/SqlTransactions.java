package io.adminplatform.persistence;

import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlConnection;
import java.util.function.Function;

public final class SqlTransactions {
    private SqlTransactions() {}

    public static <T> Future<T> write(Pool pool, Function<SqlConnection, Future<T>> work) {
        return pool.withTransaction(work);
    }

    public static <T> Future<T> readOnly(Pool pool, Function<SqlConnection, Future<T>> work) {
        return pool.withConnection(conn -> conn.query("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
                .execute().compose(ignored -> conn.begin()).compose(tx -> Future.succeededFuture()
                        .compose(ignored -> work.apply(conn))
                        .compose(result -> tx.commit().map(result),
                                failure -> tx.rollback().transform(ignored -> Future.failedFuture(failure)))));
    }
}
