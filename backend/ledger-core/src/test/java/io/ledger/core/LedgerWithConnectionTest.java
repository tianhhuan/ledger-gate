package io.ledger.core;

import io.ledger.core.command.CreateAccountCommand;
import io.ledger.core.command.CreateHoldCommand;
import io.ledger.core.command.EntryCommand;
import io.ledger.core.command.PostTxCommand;
import io.ledger.core.model.AccountStatus;
import io.ledger.core.model.AccountType;
import io.ledger.core.model.Direction;
import io.ledger.core.model.OverdraftPolicy;
import io.ledger.core.model.TxType;
import io.vertx.core.Future;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowIterator;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class LedgerWithConnectionTest {
    @Test
    void rejectsNullPoolAndNullExternalConnection() {
        assertThrows(NullPointerException.class, () -> new LedgerFacade(null));

        StubConnection stub = new StubConnection(sql -> emptyRowSet());
        LedgerFacade facade = new LedgerFacade(stubPool());
        NullPointerException error = assertThrows(NullPointerException.class, () -> facade.withConnection(null));
        assertTrue(error.getMessage().contains("connection"));
        assertTrue(stub.invokedMethods.isEmpty());
    }

    @Test
    void executesAllServicesDirectlyOnExternalConnectionWithoutStartingTransaction() throws Exception {
        LocalDateTime now = LocalDateTime.of(2026, 12, 4, 1, 0, 0);
        Row assetRow = row(Map.of(
                "asset_code", "POINT",
                "name", "Points",
                "scale", 0,
                "symbol", "pts",
                "enabled", true,
                "created_at", now,
                "updated_at", now));
        Row sourceAccountRow = row(Map.ofEntries(
                Map.entry("id", 1L),
                Map.entry("ledger_code", "MALL"),
                Map.entry("account_code", "user:1"),
                Map.entry("name", "User 1"),
                Map.entry("asset_code", "POINT"),
                Map.entry("account_type", AccountType.LIABILITY.name()),
                Map.entry("normal_side", Direction.CREDIT.name()),
                Map.entry("owner_type", "USER"),
                Map.entry("owner_id", "1"),
                Map.entry("balance", 1000L),
                Map.entry("frozen", 0L),
                Map.entry("overdraft_policy", OverdraftPolicy.FORBID.name()),
                Map.entry("status", AccountStatus.ACTIVE.name()),
                Map.entry("version", 1L),
                Map.entry("created_at", now),
                Map.entry("updated_at", now)));
        Row destAccountRow = row(Map.ofEntries(
                Map.entry("id", 2L),
                Map.entry("ledger_code", "MALL"),
                Map.entry("account_code", "merchant:1"),
                Map.entry("name", "Merchant 1"),
                Map.entry("asset_code", "POINT"),
                Map.entry("account_type", AccountType.LIABILITY.name()),
                Map.entry("normal_side", Direction.CREDIT.name()),
                Map.entry("owner_type", "MERCHANT"),
                Map.entry("owner_id", "1"),
                Map.entry("balance", 0L),
                Map.entry("frozen", 0L),
                Map.entry("overdraft_policy", OverdraftPolicy.FORBID.name()),
                Map.entry("status", AccountStatus.ACTIVE.name()),
                Map.entry("version", 1L),
                Map.entry("created_at", now),
                Map.entry("updated_at", now)));
        Row txRow = row(Map.ofEntries(
                Map.entry("id", 50L),
                Map.entry("ledger_code", "MALL"),
                Map.entry("idempotency_key", "tx-1"),
                Map.entry("tx_type", TxType.TRANSFER.name()),
                Map.entry("biz_type", "ORDER"),
                Map.entry("biz_ref_id", "O1"),
                Map.entry("payload_hash", "abc"),
                Map.entry("posted_at", now)));
        Row holdRow = row(Map.ofEntries(
                Map.entry("id", 70L),
                Map.entry("ledger_code", "MALL"),
                Map.entry("idempotency_key", "hold-1"),
                Map.entry("account_id", 1L),
                Map.entry("asset_code", "POINT"),
                Map.entry("hold_amount", 100L),
                Map.entry("settled_amount", 0L),
                Map.entry("status", "OPEN"),
                Map.entry("biz_type", "ORDER"),
                Map.entry("biz_ref_id", "O1"),
                Map.entry("payload_hash", "def"),
                Map.entry("expires_at", now.plusMinutes(30)),
                Map.entry("created_at", now),
                Map.entry("updated_at", now)));
        Row trialRow = row(Map.of(
                "kind", "TRIAL",
                "asset_code", "POINT",
                "actual", new BigDecimal("100"),
                "expected", new BigDecimal("100")));

        var stub = new StubConnection(sql -> {
            if (sql.contains("FROM ledger_asset")) return rowSet(List.of(assetRow), 0L);
            if (sql.contains("FROM ledger_account FORCE INDEX (PRIMARY)")) return rowSet(List.of(sourceAccountRow, destAccountRow), 0L);
            if (sql.contains("FROM ledger_account WHERE ledger_code = ? AND account_code = ?")) return emptyRowSet();
            if (sql.contains("INSERT INTO ledger_account")) return rowSet(List.of(), 1L);
            if (sql.contains("FROM ledger_account WHERE id = ?")) return rowSet(List.of(sourceAccountRow), 0L);
            if (sql.contains("FROM ledger_tx WHERE ledger_code = ? AND idempotency_key = ?")) return emptyRowSet();
            if (sql.contains("INSERT INTO ledger_tx")) return rowSet(List.of(), 50L);
            if (sql.contains("FROM ledger_tx WHERE id = ?")) return rowSet(List.of(txRow), 0L);
            if (sql.contains("FROM ledger_entry WHERE tx_id = ?")) return emptyRowSet();
            if (sql.contains("FROM ledger_hold WHERE ledger_code = ? AND idempotency_key = ?")) return emptyRowSet();
            if (sql.contains("INSERT INTO ledger_hold")) return rowSet(List.of(), 70L);
            if (sql.contains("FROM ledger_hold WHERE id = ?")) return rowSet(List.of(holdRow), 0L);
            if (sql.contains("WITH account_balances")) return rowSet(List.of(trialRow), 0L);
            return emptyRowSet();
        });

        LedgerFacade root = new LedgerFacade(stubPool());
        LedgerFacade bound = root.withConnection(stub.proxy);

        assertEquals("POINT", await(bound.assets().getAsset("POINT")).assetCode());
        assertEquals(1L, await(bound.accounts().createOrGetAccount(new CreateAccountCommand(
                "MALL", "user:1", "User 1", "POINT", AccountType.LIABILITY, Direction.CREDIT,
                "USER", "1", OverdraftPolicy.FORBID, null))).id());
        assertEquals(50L, await(bound.posting().postTransaction(new PostTxCommand(
                "MALL", "tx-1", TxType.TRANSFER,
                List.of(
                        new EntryCommand(1L, "POINT", Direction.DEBIT, 100L),
                        new EntryCommand(2L, "POINT", Direction.CREDIT, 100L)),
                "ORDER", "O1", "memo", null, "system"))).transaction().id());
        assertEquals(70L, await(bound.holds().createHold(new CreateHoldCommand(
                "MALL", "hold-1", 1L, "POINT", 100L, Instant.now().plusSeconds(600), "ORDER", "O1", "hold", null))).id());
        assertTrue(await(bound.reconciliation().reconcile("MALL")).balanced());

        assertFalse(stub.executedSql.isEmpty());
        assertFalse(stub.invokedMethods.contains("begin"));
        assertFalse(stub.invokedMethods.contains("close"));
        assertFalse(stub.invokedMethods.contains("transaction"));
    }

    private static io.vertx.sqlclient.Pool stubPool() {
        return (io.vertx.sqlclient.Pool) Proxy.newProxyInstance(
                LedgerWithConnectionTest.class.getClassLoader(),
                new Class<?>[]{io.vertx.sqlclient.Pool.class},
                (proxy, method, args) -> {
                    throw new AssertionError("Pool should not be invoked in withConnection mode: " + method.getName());
                });
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static final class StubConnection {
        final List<String> invokedMethods = new ArrayList<>();
        final List<String> executedSql = new ArrayList<>();
        final SqlConnection proxy;

        StubConnection(Function<String, RowSet<Row>> responder) {
            this.proxy = (SqlConnection) Proxy.newProxyInstance(
                    LedgerWithConnectionTest.class.getClassLoader(),
                    new Class<?>[]{SqlConnection.class},
                    (p, method, args) -> {
                        invokedMethods.add(method.getName());
                        if ("begin".equals(method.getName()) || "close".equals(method.getName())
                                || "transaction".equals(method.getName())) {
                            throw new AssertionError("External SqlConnection must not manage tx lifecycle: " + method.getName());
                        }
                        if ("preparedQuery".equals(method.getName())) {
                            String sql = (String) args[0];
                            return preparedQuery(sql, responder);
                        }
                        throw new UnsupportedOperationException("Unexpected SqlConnection method: " + method.getName());
                    });
        }

        @SuppressWarnings("unchecked")
        private PreparedQuery<RowSet<Row>> preparedQuery(String sql, Function<String, RowSet<Row>> responder) {
            return (PreparedQuery<RowSet<Row>>) Proxy.newProxyInstance(
                    LedgerWithConnectionTest.class.getClassLoader(),
                    new Class<?>[]{PreparedQuery.class},
                    (p, method, args) -> {
                        if ("execute".equals(method.getName()) || "executeBatch".equals(method.getName())) {
                            executedSql.add(sql);
                            return Future.succeededFuture(responder.apply(sql));
                        }
                        throw new UnsupportedOperationException("Unexpected PreparedQuery method: " + method.getName());
                    });
        }
    }

    private static RowSet<Row> emptyRowSet() {
        return rowSet(List.of(), 0L);
    }

    @SuppressWarnings("unchecked")
    private static RowSet<Row> rowSet(List<Row> rows, long lastInsertedId) {
        return (RowSet<Row>) Proxy.newProxyInstance(
                LedgerWithConnectionTest.class.getClassLoader(),
                new Class<?>[]{RowSet.class},
                (p, method, args) -> switch (method.getName()) {
                    case "size", "rowCount" -> rows.size();
                    case "iterator" -> rowIterator(rows);
                    case "spliterator" -> rows.spliterator();
                    case "forEach" -> {
                        rows.forEach((java.util.function.Consumer<Row>) args[0]);
                        yield null;
                    }
                    case "property" -> args[0] == MySQLClient.LAST_INSERTED_ID ? lastInsertedId : null;
                    default -> throw new UnsupportedOperationException("Unexpected RowSet method: " + method.getName());
                });
    }

    @SuppressWarnings("unchecked")
    private static RowIterator<Row> rowIterator(List<Row> rows) {
        var it = rows.iterator();
        return (RowIterator<Row>) Proxy.newProxyInstance(
                LedgerWithConnectionTest.class.getClassLoader(),
                new Class<?>[]{RowIterator.class},
                (p, method, args) -> switch (method.getName()) {
                    case "hasNext" -> it.hasNext();
                    case "next" -> it.next();
                    default -> throw new UnsupportedOperationException("Unexpected RowIterator method: " + method.getName());
                });
    }

    private static Row row(Map<String, Object> values) {
        return (Row) Proxy.newProxyInstance(
                LedgerWithConnectionTest.class.getClassLoader(),
                new Class<?>[]{Row.class},
                (p, method, args) -> switch (method.getName()) {
                    case "getString" -> (String) values.get(args[0]);
                    case "getInteger" -> (Integer) values.get(args[0]);
                    case "getLong" -> (Long) values.get(args[0]);
                    case "getBoolean" -> (Boolean) values.get(args[0]);
                    case "getLocalDateTime" -> (LocalDateTime) values.get(args[0]);
                    case "getJsonObject" -> values.get(args[0]);
                    case "getBigDecimal" -> (BigDecimal) values.get(args[0]);
                    case "getColumnIndex" -> values.containsKey(args[0]) ? 0 : -1;
                    case "getValue" -> values.get(args[0]);
                    default -> throw new UnsupportedOperationException("Unexpected Row method: " + method.getName());
                });
    }
}
