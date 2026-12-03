package io.ledger.core;

import io.ledger.core.command.*;
import io.ledger.core.error.LedgerErrorCode;
import io.ledger.core.error.LedgerException;
import io.ledger.core.model.*;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.mysqlclient.MySQLBuilder;
import io.vertx.mysqlclient.MySQLConnectOptions;
import io.vertx.mysqlclient.SslMode;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.*;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import static io.ledger.core.error.LedgerErrorCode.*;
import static io.ledger.core.model.Direction.*;
import static io.ledger.core.model.OverdraftPolicy.*;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
final class LedgerMySqlTest {
    private static final int TEST_CONNECTIONS = 2;
    private static final String FIRST = "L1_TEST_ASSET";
    private static final String SECOND = "L1_TEST_EXCHANGE";

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 18);
    private final String database = "tmp_verify_" + suffix;
    private final String user = "tmp_user_" + suffix;
    private Vertx vertx;
    private Pool pool;
    private LedgerFacade ledger;
    private String ledgerCode;

    @BeforeAll
    void provision() throws Exception {
        String adminPassword = System.getenv("IT_MYSQL_ADMIN_PASSWORD");
        boolean configured = adminPassword != null && !adminPassword.isBlank();
        String message = "Set IT_MYSQL_ADMIN_PASSWORD to run the isolated MySQL 8 ledger tests";
        if (Boolean.getBoolean("it.requireRealServices") && !configured) throw new IllegalStateException(message);
        Assumptions.assumeTrue(configured, message);
        vertx = Vertx.vertx(new VertxOptions().setEventLoopPoolSize(4));
        String password = UUID.randomUUID().toString();
        Pool admin = adminPool();
        try {
            String version = await(admin.query("SELECT VERSION()").execute()).iterator().next().getString(0);
            assertTrue(version.startsWith("8."), version);
            await(admin.query("CREATE DATABASE " + database + " CHARACTER SET utf8mb4").execute());
            await(admin.query("CREATE USER '" + user + "'@'%' IDENTIFIED BY '" + password + "'").execute());
            await(admin.query("GRANT ALL PRIVILEGES ON " + database + ".* TO '" + user + "'@'%'").execute());
        } finally {
            await(admin.close());
        }
        pool = pool(user, password, database, TEST_CONNECTIONS);

        Path root = Path.of("").toAbsolutePath();
        Path ddl = Path.of("db/migrations/V003__ledger_core.sql");
        while (root != null && !Files.isRegularFile(root.resolve(ddl))) root = root.getParent();
        assertNotNull(root, "Repository root must contain the V003 migration");
        for (String statement : Files.readString(root.resolve(ddl)).split(";")) {
            if (!statement.isBlank()) await(pool.query(statement).execute());
        }
        // Establish independent sessions before starting the load to keep connection setup out of the workload.
        var connections = new ArrayList<SqlConnection>();
        try {
            for (int i = 0; i < TEST_CONNECTIONS; i++) connections.add(await(pool.getConnection()));
        } finally {
            await(Future.all(connections.stream().map(SqlConnection::close).toList()));
        }
        ledger = new LedgerFacade(pool);
        await(ledger.assets().registerAsset(new RegisterAssetCommand(FIRST, "Test points", 0, "pts")));
        await(ledger.assets().registerAsset(new RegisterAssetCommand(SECOND, "Test currency", 9, "$")));
    }

    private Pool pool(String username, String password, String schema, int maxSize) {
        var env = System.getenv();
        var options = new MySQLConnectOptions().setHost(env.getOrDefault("IT_MYSQL_HOST", "127.0.0.1"))
                .setPort(Integer.parseInt(env.getOrDefault("IT_MYSQL_PORT", "3306")))
                .setUser(username).setPassword(password).setDatabase(schema).setSslMode(SslMode.DISABLED)
                .setCharset("utf8mb4");
        return MySQLBuilder.pool().using(vertx).connectingTo(options).with(new PoolOptions().setMaxSize(maxSize)).build();
    }

    private Pool adminPool() {
        return pool(System.getenv().getOrDefault("IT_MYSQL_ADMIN_USER", "root"),
                System.getenv("IT_MYSQL_ADMIN_PASSWORD"), "information_schema", 1);
    }

    @BeforeEach
    void isolateLedger() {
        ledgerCode = UUID.randomUUID().toString();
    }

    @AfterEach
    void removeLedger() throws Exception {
        if (ledgerCode == null || pool == null) return;
        await(pool.withTransaction(conn -> conn.preparedQuery("DELETE FROM ledger_entry WHERE ledger_code = ?")
                .execute(Tuple.of(ledgerCode))
                .compose(ignored -> conn.preparedQuery("DELETE FROM ledger_hold WHERE ledger_code = ?").execute(Tuple.of(ledgerCode)))
                .compose(ignored -> conn.preparedQuery("DELETE FROM ledger_tx WHERE ledger_code = ?").execute(Tuple.of(ledgerCode)))
                .compose(ignored -> conn.preparedQuery("DELETE FROM ledger_account WHERE ledger_code = ?").execute(Tuple.of(ledgerCode)))));
    }

    @AfterAll
    void removeDatabaseAndUser() throws Exception {
        if (vertx == null) return;
        var failures = new ArrayList<Exception>();
        if (pool != null) cleanup(pool.close(), failures);
        Pool admin = adminPool();
        cleanup(admin.query("DROP DATABASE IF EXISTS " + database).execute(), failures);
        cleanup(admin.query("DROP USER IF EXISTS '" + user + "'@'%'").execute(), failures);
        cleanup(admin.close(), failures);
        cleanup(vertx.close(), failures);
        if (!failures.isEmpty()) {
            var failure = new IllegalStateException("Could not clean up ledger MySQL test resources");
            failures.forEach(failure::addSuppressed);
            throw failure;
        }
    }

    private static void cleanup(Future<?> action, List<Exception> failures) {
        try {
            await(action);
        } catch (Exception cause) {
            failures.add(cause);
        }
    }

    @Test
    void splitAndExchangeAreAtomicAndEveryLegHasAnExactRunningBalance() throws Exception {
        Account source = asset("source", FIRST, ALLOW);
        Account recipient = asset("recipient", FIRST, FORBID);
        Account fees = asset("fees", FIRST, FORBID);
        var split = post("split", List.of(leg(source, CREDIT, 100), leg(recipient, DEBIT, 98), leg(fees, DEBIT, 2)));
        assertEquals(List.of(-100L, 98L, 2L), split.entries().stream().map(LedgerEntry::balanceAfter).toList());

        Account usd = asset("usd", SECOND, ALLOW);
        Account payout = asset("payout", SECOND, FORBID);
        post("exchange", List.of(leg(recipient, CREDIT, 10), leg(source, DEBIT, 10),
                leg(usd, CREDIT, 123_456_789), leg(payout, DEBIT, 123_456_789)));
        assertEquals(88, balance(recipient));
        assertEquals(123_456_789, balance(payout));
        failure(LEDGER_UNBALANCED_TX, ledger.posting().postTransaction(command("cross-asset-net-zero",
                List.of(leg(recipient, CREDIT, 7), leg(payout, DEBIT, 7)), null)));
        failure(LEDGER_INSUFFICIENT_BALANCE, ledger.posting().postTransaction(command("atomic-failure",
                List.of(leg(recipient, CREDIT, 1), leg(source, DEBIT, 1), leg(payout, CREDIT, 123_456_790L),
                        leg(usd, DEBIT, 123_456_790L)), null)));
        assertEquals(88, balance(recipient));

        var repeated = post("repeated", List.of(leg(source, CREDIT, 3), leg(fees, DEBIT, 1), leg(fees, DEBIT, 2)));
        assertEquals(List.of(3L, 5L), repeated.entries().subList(1, 3).stream().map(LedgerEntry::balanceAfter).toList());
        var statement = await(ledger.accounts().listAccountEntries(ledgerCode, fees.id(), 1, 2));
        assertEquals(3, statement.total());
        assertEquals(List.of(5L, 3L), statement.items().stream().map(item -> item.entry().balanceAfter()).toList());

        Account large = asset("large", FIRST, FORBID);
        Account largeSource = asset("large-source", FIRST, ALLOW);
        post("max", transfer(largeSource, large, Long.MAX_VALUE));
        failure(LEDGER_ARITHMETIC_OVERFLOW, ledger.posting().postTransaction(command("overflow", transfer(source, large, 1), null)));
        assertEquals(Long.MAX_VALUE, balance(large));
        assertEquals(-93, balance(source));
        assertEquals(4, count("ledger_tx"));
        var report = balanced();
        assertEquals(BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.valueOf(113)),
                report.trialBalances().stream().filter(row -> row.assetCode().equals(FIRST)).findFirst().orElseThrow().debit());
    }

    @Test
    void fiftyConcurrentDebitsAllowExactlyThirtyThree() throws Exception {
        Account bank = asset("bank", FIRST, ALLOW);
        Account wallet = asset("wallet", FIRST, FORBID);
        Account spent = asset("spent", FIRST, FORBID);
        post("fund", transfer(bank, wallet, 1000));
        var runs = concurrent(50, i -> ledger.posting().postTransaction(command("spend-" + i, transfer(wallet, spent, 30), null)));
        assertResults(runs, 33, LEDGER_INSUFFICIENT_BALANCE);
        assertEquals(10, balance(wallet));
        assertEquals(990, balance(spent));
        assertEquals(34, count("ledger_tx"));
        assertEquals(68, count("ledger_entry"));
        balanced();
    }

    @Test
    void oneHundredCrossTransfersFinishWithoutDeadlocksOrFailures() throws Exception {
        Account bank = asset("bank", FIRST, ALLOW);
        Account a = asset("a", FIRST, FORBID);
        Account b = asset("b", FIRST, FORBID);
        post("fund", List.of(leg(bank, CREDIT, 200), leg(a, DEBIT, 100), leg(b, DEBIT, 100)));
        var runs = concurrent(100, i -> ledger.posting().postTransaction(command("cross-" + i,
                i % 2 == 0 ? transfer(a, b, 1) : transfer(b, a, 1), null)));
        assertResults(runs, 100, null);
        assertEquals(100, balance(a));
        assertEquals(100, balance(b));
        assertEquals(101, count("ledger_tx"));
        balanced();
    }

    @Test
    void twentyConcurrentIdenticalCommandsPostOnceAndTamperingConflicts() throws Exception {
        Account source = asset("source", FIRST, ALLOW);
        Account target = asset("target", FIRST, FORBID);
        var meta = new JsonObject("{\"z\":0,\"a\":{\"y\":2,\"x\":1}}");
        var runs = concurrent(20, i -> ledger.posting().postTransaction(command("same", transfer(source, target, 19), meta)));
        assertResults(runs, 20, null);
        Posting original = runs.getFirst().value();
        assertTrue(runs.stream().allMatch(run -> original.equals(run.value())));
        assertEquals(meta, original.transaction().metadata());
        assertEquals(original.transaction().postedAt().truncatedTo(ChronoUnit.MILLIS), original.transaction().postedAt());
        assertEquals(original, await(ledger.posting().postTransaction(command("same", transfer(source, target, 19),
                new JsonObject("{\"a\":{\"x\":1,\"y\":2},\"z\":0}")))));
        failure(LEDGER_IDEMPOTENCY_CONFLICT,
                ledger.posting().postTransaction(command("same", transfer(source, target, 20), meta)));
        assertEquals(19, balance(target));
        assertEquals(1, count("ledger_tx"));
        assertEquals(2, count("ledger_entry"));
        balanced();
    }

    @Test
    void tenConcurrentReversalsHaveOneWinnerAndItsKeyReplays() throws Exception {
        Account source = asset("source", FIRST, ALLOW);
        Account target = asset("target", FIRST, FORBID);
        var original = post("original", transfer(source, target, 28));
        long id = original.transaction().id();
        var runs = concurrent(10, i -> ledger.posting().reverseTransaction(reverse("reverse-" + i, id)));
        assertResults(runs, 1, LEDGER_ALREADY_REVERSED);
        Posting winner = runs.stream().filter(run -> run.error() == null).findFirst().orElseThrow().value();
        assertEquals(id, winner.transaction().reversalOfTxId());
        assertEquals(winner, await(ledger.posting().reverseTransaction(reverse(winner.transaction().idempotencyKey(), id))));
        failure(LEDGER_INVALID_ARGUMENT, ledger.posting().reverseTransaction(reverse("reverse-reversal", winner.transaction().id())));
        failure(LEDGER_IDEMPOTENCY_CONFLICT, ledger.posting().reverseTransaction(reverse("original", id)));
        assertEquals(0, balance(source));
        assertEquals(0, balance(target));
        assertEquals(2, count("ledger_tx"));
        balanced();
    }

    @Test
    void concurrentHoldsPartiallySettleVoidAndExpireExactlyOnce() throws Exception {
        Account bank = asset("bank", FIRST, ALLOW);
        Account wallet = asset("wallet", FIRST, FORBID);
        Account vendor = asset("vendor", FIRST, FORBID);
        Account fees = asset("fees", FIRST, FORBID);
        post("fund", transfer(bank, wallet, 100));
        Instant future = Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MILLIS);

        var holds = concurrent(10, i -> ledger.holds().createHold(hold("reserve-" + i, wallet, 30, future)));
        assertResults(holds, 3, LEDGER_INSUFFICIENT_BALANCE);
        assertEquals(90, account(wallet).frozen());
        failure(LEDGER_INVALID_ARGUMENT, ledger.accounts().updateAccountStatus(ledgerCode, wallet.id(), AccountStatus.CLOSED));
        failure(LEDGER_INVALID_ARGUMENT, ledger.holds().createHold(hold("invalid-date", wallet, 1, Instant.MAX)));
        var open = holds.stream().filter(run -> run.error() == null).map(Outcome::value).toList();
        var create = hold("hold-retry", wallet, 10, future);
        var replays = concurrent(20, i -> ledger.holds().createHold(create));
        assertResults(replays, 20, null);
        Hold reserved = replays.getFirst().value();
        assertTrue(replays.stream().allMatch(run -> reserved.equals(run.value())));
        assertEquals(future, reserved.expiresAt());
        failure(LEDGER_IDEMPOTENCY_CONFLICT, ledger.holds().createHold(hold("hold-retry", wallet, 9, future)));

        var settle = new SettleHoldCommand(ledgerCode, open.getFirst().id(), "settle", 21,
                List.of(leg(vendor, DEBIT, 20), leg(fees, DEBIT, 1)), "fee included", null, null);
        failure(LEDGER_UNBALANCED_TX, ledger.holds().settleHold(new SettleHoldCommand(ledgerCode, settle.holdId(),
                "bad-settlement", 21, List.of(leg(vendor, DEBIT, 20)), null, null, null)));
        assertEquals(100, account(wallet).frozen());
        var settlements = concurrent(8, i -> ledger.holds().settleHold(settle));
        assertResults(settlements, 8, null);
        var settled = settlements.getFirst().value();
        assertTrue(settlements.stream().allMatch(run -> settled.equals(run.value())));
        assertEquals(HoldStatus.SETTLED, settled.status());
        assertEquals(21, settled.settledAmount());
        assertEquals(TxType.HOLD_SETTLE, await(ledger.posting().getTransaction(ledgerCode, settled.settleTxId())).transaction().txType());
        assertEquals(79, balance(wallet));
        assertEquals(70, account(wallet).frozen());
        assertEquals(20, balance(vendor));
        assertEquals(1, balance(fees));
        failure(LEDGER_HOLD_INVALID_STATE, ledger.holds().settleHold(new SettleHoldCommand(ledgerCode,
                settled.id(), "different", 21, settle.counterpartEntries(), null, null, null)));

        Hold zero = await(ledger.holds().settleHold(new SettleHoldCommand(ledgerCode, open.get(1).id(),
                "zero", 0, List.of(), null, null, null)));
        assertEquals(HoldStatus.VOIDED, zero.status());
        assertNull(zero.settleTxId());
        assertEquals(40, account(wallet).frozen());
        var voidCommand = new VoidHoldCommand(ledgerCode, reserved.id());
        assertEquals(await(ledger.holds().voidHold(voidCommand)), await(ledger.holds().voidHold(voidCommand)));
        assertEquals(30, account(wallet).frozen());

        // Put the existing OPEN hold in the past using the same MySQL clock as the scanner.
        sql("UPDATE ledger_hold SET expires_at = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND WHERE id = ?", open.get(2).id());
        var expiry = concurrent(2, i -> ledger.holds().expireOverdueHolds(10));
        assertResults(expiry, 2, null);
        assertEquals(1, expiry.stream().mapToInt(Outcome::value).sum());
        assertEquals(HoldStatus.EXPIRED, await(ledger.holds().getHold(ledgerCode, open.get(2).id())).status());
        assertEquals(0, account(wallet).frozen());
        assertEquals(2, count("ledger_tx"));
        balanced();
    }

    @Test
    void reconciliationPinpointsEachTamperedSnapshotAndPerAssetTrialImbalance() throws Exception {
        Account source = asset("source", FIRST, ALLOW);
        Account target = asset("target", FIRST, FORBID);
        Posting posting = post("fund", transfer(source, target, 20));
        await(ledger.holds().createHold(hold("hold", target, 7, Instant.now().plusSeconds(60))));
        balanced();
        sql("UPDATE ledger_account SET balance = 19 WHERE id = ?", target.id());
        var inconsistent = await(ledger.reconciliation().reconcile(ledgerCode));
        assertFalse(inconsistent.balanced());
        assertEquals(List.of(new ReconcileReport.AccountMismatch(target.id(), FIRST, 19, BigInteger.valueOf(20))),
                inconsistent.balanceMismatches());
        assertTrue(inconsistent.frozenMismatches().isEmpty());
        sql("UPDATE ledger_account SET balance = 20, frozen = 6 WHERE id = ?", target.id());
        inconsistent = await(ledger.reconciliation().reconcile(ledgerCode));
        assertFalse(inconsistent.balanced());
        assertTrue(inconsistent.balanceMismatches().isEmpty());
        assertEquals(List.of(new ReconcileReport.AccountMismatch(target.id(), FIRST, 6, BigInteger.valueOf(7))),
                inconsistent.frozenMismatches());
        sql("UPDATE ledger_entry SET amount = 21 WHERE id = ?", posting.entries().getLast().id());
        inconsistent = await(ledger.reconciliation().reconcile(ledgerCode));
        assertEquals(List.of(new ReconcileReport.TrialBalance(FIRST, BigInteger.valueOf(21), BigInteger.valueOf(20))),
                inconsistent.trialBalances());
        assertFalse(inconsistent.trialBalances().getFirst().balanced());
    }

    @Test
    void assetScaleAndConcurrentAccountIdentityRemainStable() throws Exception {
        String asset = "test-" + ledgerCode.substring(0, 20);
        try {
            await(ledger.assets().registerAsset(new RegisterAssetCommand(asset, "Asset", 2, "¥")));
            failure(LEDGER_INVALID_ARGUMENT,
                    ledger.assets().registerAsset(new RegisterAssetCommand(asset, "Asset", 3, "¥")));
            var metadata = new JsonObject().put("tag", 1);
            var create = new CreateAccountCommand(ledgerCode, "owned", "Owned", asset, AccountType.LIABILITY, CREDIT,
                    "USER", "user-7", SOFT_LIMIT, metadata);
            var results = concurrent(20, i -> ledger.accounts().createOrGetAccount(create));
            assertResults(results, 20, null);
            Account owned = results.getFirst().value();
            assertTrue(results.stream().allMatch(result -> owned.equals(result.value())));
            assertEquals(metadata, owned.metadata());
            failure(LEDGER_ACCOUNT_CONFLICT, ledger.accounts().createOrGetAccount(new CreateAccountCommand(
                    ledgerCode, "owned", "Owned", asset, AccountType.LIABILITY, DEBIT, "USER", "user-7", SOFT_LIMIT, null)));
            var list = await(ledger.accounts().listAccounts(new AccountQuery(ledgerCode, asset, AccountType.LIABILITY,
                    "USER", "user-7", AccountStatus.ACTIVE, "user-", 1, 20)));
            assertEquals(List.of(owned), list.items());
            assertEquals(1, list.total());
            assertFalse(await(ledger.assets().setAssetEnabled(asset, false)).enabled());
            failure(LEDGER_INVALID_ARGUMENT, ledger.accounts().createOrGetAccount(new CreateAccountCommand(
                    ledgerCode, "fresh", "Fresh", asset, AccountType.ASSET, DEBIT, null, null, FORBID, null)));
            assertEquals(AccountStatus.FROZEN,
                    await(ledger.accounts().updateAccountStatus(ledgerCode, owned.id(), AccountStatus.FROZEN)).status());
            assertEquals(AccountStatus.CLOSED,
                    await(ledger.accounts().updateAccountStatus(ledgerCode, owned.id(), AccountStatus.CLOSED)).status());
            assertEquals(1, count("ledger_account"));
            balanced();
        } finally {
            sql("DELETE FROM ledger_asset WHERE asset_code = ?", asset);
        }
    }

    private Account asset(String code, String asset, OverdraftPolicy policy) throws Exception {
        return await(ledger.accounts().createOrGetAccount(new CreateAccountCommand(ledgerCode, code, code,
                asset, AccountType.ASSET, DEBIT, null, null, policy, null)));
    }

    private static EntryCommand leg(Account account, Direction direction, long amount) {
        return new EntryCommand(account.id(), account.assetCode(), direction, amount);
    }

    private static List<EntryCommand> transfer(Account from, Account to, long amount) {
        return List.of(leg(from, CREDIT, amount), leg(to, DEBIT, amount));
    }

    private PostTxCommand command(String key, List<EntryCommand> entries, JsonObject metadata) {
        return new PostTxCommand(ledgerCode, key, TxType.TRANSFER, entries, "test", "test-ref", null, metadata, "test");
    }

    private Posting post(String key, List<EntryCommand> entries) throws Exception {
        return await(ledger.posting().postTransaction(command(key, entries, null)));
    }

    private ReverseTxCommand reverse(String key, long id) {
        return new ReverseTxCommand(ledgerCode, key, id, "reverse", null, "test");
    }

    private CreateHoldCommand hold(String key, Account account, long amount, Instant expiry) {
        return new CreateHoldCommand(ledgerCode, key, account.id(), account.assetCode(), amount, expiry,
                "test", "hold-ref", null, null);
    }

    private Account account(Account account) throws Exception {
        return await(ledger.accounts().getAccount(ledgerCode, account.id()));
    }

    private long balance(Account account) throws Exception {
        return account(account).balance();
    }

    private RowSet<Row> sql(String sql, Object... args) throws Exception {
        return await(pool.preparedQuery(sql).execute(Tuple.wrap(args)));
    }

    private long count(String table) throws Exception {
        return sql("SELECT COUNT(*) FROM " + table + " WHERE ledger_code = ?", ledgerCode).iterator().next().getLong(0);
    }

    private ReconcileReport balanced() throws Exception {
        var report = await(ledger.reconciliation().reconcile(ledgerCode));
        assertTrue(report.balanced(), report.toString());
        return report;
    }

    private static void failure(LedgerErrorCode expected, Future<?> result) {
        assertCode(expected, assertThrows(ExecutionException.class, () -> await(result)).getCause());
    }

    private static void assertCode(LedgerErrorCode expected, Throwable error) {
        assertEquals(expected, assertInstanceOf(LedgerException.class, error).code(), error::toString);
    }

    private static <T> void assertResults(List<Outcome<T>> results, long success, LedgerErrorCode failure) {
        for (var result : results) {
            if (result.error() != null) {
                if (failure == null) fail("Unexpected concurrent failure", result.error());
                assertCode(failure, result.error());
            }
        }
        assertEquals(success, results.stream().filter(result -> result.error() == null).count());
    }

    private static <T> List<Outcome<T>> concurrent(int count, IntFunction<Future<T>> operation) throws Exception {
        Promise<Void> start = Promise.promise();
        var futures = new ArrayList<Future<Outcome<T>>>(count);
        for (int i = 0; i < count; i++) {
            int request = i;
            futures.add(start.future().compose(ignored -> operation.apply(request))
                    .map(value -> new Outcome<T>(value, null))
                    .recover(error -> Future.succeededFuture(new Outcome<>(null, error))));
        }
        start.complete();
        await(Future.all(futures));
        return futures.stream().map(Future::result).toList();
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(60, TimeUnit.SECONDS);
    }

    private record Outcome<T>(T value, Throwable error) {}
}
