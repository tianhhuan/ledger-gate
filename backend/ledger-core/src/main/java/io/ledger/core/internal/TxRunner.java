package io.ledger.core.internal;

import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import java.util.Objects;
import java.util.function.Function;

/**
 * Execution strategy separating pool-managed transactions from caller-owned {@link SqlConnection} passthrough.
 */
interface TxRunner {
    <T> Future<T> inTx(Function<SqlConnection, Future<T>> work);

    SqlClient client();

    static TxRunner ofPool(Pool pool) {
        Objects.requireNonNull(pool, "pool");
        return new TxRunner() {
            @Override
            public <T> Future<T> inTx(Function<SqlConnection, Future<T>> work) {
                return pool.withTransaction(work);
            }

            @Override
            public SqlClient client() {
                return pool;
            }
        };
    }

    static TxRunner ofConnection(SqlConnection connection) {
        Objects.requireNonNull(connection, "connection");
        return new TxRunner() {
            @Override
            public <T> Future<T> inTx(Function<SqlConnection, Future<T>> work) {
                try {
                    return work.apply(connection);
                } catch (Throwable failure) {
                    return Future.failedFuture(failure);
                }
            }

            @Override
            public SqlClient client() {
                return connection;
            }
        };
    }
}
