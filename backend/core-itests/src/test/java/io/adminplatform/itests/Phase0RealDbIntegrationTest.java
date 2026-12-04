package io.adminplatform.itests;

import io.adminplatform.api.OutboxEvent;
import io.adminplatform.api.OutboxHandler;
import io.adminplatform.api.OutboxPublishRequest;
import io.adminplatform.persistence.OutboxDispatcher;
import io.adminplatform.persistence.OutboxRepository;
import io.adminplatform.persistence.SchemaBaseline;
import io.ledger.core.LedgerFacade;
import io.ledger.core.command.CreateAccountCommand;
import io.ledger.core.command.CreateHoldCommand;
import io.ledger.core.command.EntryCommand;
import io.ledger.core.command.PostTxCommand;
import io.ledger.core.command.RegisterAssetCommand;
import io.ledger.core.model.Account;
import io.ledger.core.model.AccountType;
import io.ledger.core.model.Direction;
import io.ledger.core.model.Hold;
import io.ledger.core.model.HoldStatus;
import io.ledger.core.model.OverdraftPolicy;
import io.ledger.core.model.Posting;
import io.ledger.core.model.TxType;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import io.vertx.mysqlclient.MySQLBuilder;
import io.vertx.mysqlclient.MySQLConnectOptions;
import io.vertx.mysqlclient.SslMode;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
final class Phase0RealDbIntegrationTest {
    private static final String ASSET = "P0_POINT";

    @TempDir
    static Path artifacts;
    private TestEnvironment env;
    private Pool constrainedPool;
    private LedgerFacade ledger;
    private OutboxRepository outbox;

    @BeforeAll
    void setUp() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        // Simulate an existing V001..V011 database upgrading through V012 and V013, then check SchemaBaseline.
        env.provisionThrough(11);
        env.migrate(12, true);
        env.migrate(13, true);
        await(new SchemaBaseline(env.setup).verify());

        int poolSize = Integer.parseInt(TestEnvironment.env("MYSQL_POOL_SIZE", "2"));
        var options = new MySQLConnectOptions()
                .setHost(env.host)
                .setPort(env.mysqlPort)
                .setUser(env.user)
                .setPassword(env.password)
                .setDatabase(env.db)
                .setSslMode(SslMode.DISABLED)
                .setCharset("utf8mb4");
        constrainedPool = MySQLBuilder.pool()
                .using(env.vertx)
                .connectingTo(options)
                .with(new PoolOptions().setMaxSize(Math.min(poolSize, 2)))
                .build();
        ledger = new LedgerFacade(constrainedPool);
        outbox = new OutboxRepository(constrainedPool);
        await(ledger.assets().registerAsset(new RegisterAssetCommand(ASSET, "Phase0 Points", 0, "pts")));
    }

    @AfterAll
    void tearDown() throws Exception {
        if (constrainedPool != null) {
            await(constrainedPool.close());
        }
        if (env != null) {
            env.close();
        }
    }

    @Test
    void withConnectionCommitsAndRollsBackAtomicallyAcrossLedgerAndOutboxUnderPoolSizeTwo() throws Exception {
        String ledgerCode = "p0-tx-" + UUID.randomUUID().toString().substring(0, 8);
        Account funding = await(ledger.accounts().createOrGetAccount(new CreateAccountCommand(
                ledgerCode, "funding", "Funding", ASSET, AccountType.ASSET, Direction.DEBIT,
                null, null, OverdraftPolicy.ALLOW, null)));
        Account wallet = await(ledger.accounts().createOrGetAccount(new CreateAccountCommand(
                ledgerCode, "wallet", "Wallet", ASSET, AccountType.LIABILITY, Direction.CREDIT,
                "USER", "u-1", OverdraftPolicy.FORBID, null)));
        Account merchant = await(ledger.accounts().createOrGetAccount(new CreateAccountCommand(
                ledgerCode, "merchant", "Merchant", ASSET, AccountType.LIABILITY, Direction.CREDIT,
                "MERCHANT", "m-1", OverdraftPolicy.FORBID, null)));

        // Fund wallet with 500 points (credit liability wallet, debit asset funding).
        await(ledger.posting().postTransaction(new PostTxCommand(
                ledgerCode, "fund-1", TxType.GRANT,
                List.of(
                        new EntryCommand(funding.id(), ASSET, Direction.DEBIT, 500L),
                        new EntryCommand(wallet.id(), ASSET, Direction.CREDIT, 500L)),
                "ORDER", "fund-1", "seed wallet", null, "p0-test")));

        // 1. Cross-table atomic commit inside one outer pool.withTransaction(conn -> ...)
        String commitTopic = "p0.order.paid." + UUID.randomUUID().toString().substring(0, 6);
        String commitBizKey = "order:commit:1";
        Instant holdExpiry = Instant.now().plusSeconds(300);

        record CommitResult(Hold hold, Posting posting, long outboxId) {}
        CommitResult committed = await(constrainedPool.withTransaction(conn -> {
            LedgerFacade bound = ledger.withConnection(conn);
            return bound.holds().createHold(new CreateHoldCommand(
                            ledgerCode, "hold-commit-1", wallet.id(), ASSET, 120L, holdExpiry,
                            "ORDER", "O-100", "reserve points", null))
                    .compose(hold -> bound.posting().postTransaction(new PostTxCommand(
                                    ledgerCode, "post-commit-1", TxType.TRANSFER,
                                    List.of(
                                            new EntryCommand(wallet.id(), ASSET, Direction.DEBIT, 80L),
                                            new EntryCommand(merchant.id(), ASSET, Direction.CREDIT, 80L)),
                                    "ORDER", "O-100", "direct pay", null, "p0-test"))
                            .compose(posting -> outbox.append(conn, OutboxPublishRequest.immediate(
                                            commitTopic, commitBizKey,
                                            new JsonObject().put("orderId", "O-100").put("txId", posting.transaction().id()),
                                            "trace-commit-1"))
                                    .map(outboxId -> new CommitResult(hold, posting, outboxId))));
        }));

        assertTrue(committed.outboxId() > 0);
        assertEquals(HoldStatus.OPEN, committed.hold().status());
        assertEquals(420L, await(ledger.accounts().getAccount(ledgerCode, wallet.id())).balance());
        assertEquals(120L, await(ledger.accounts().getAccount(ledgerCode, wallet.id())).frozen());
        assertEquals(80L, await(ledger.accounts().getAccount(ledgerCode, merchant.id())).balance());
        assertTrue(await(ledger.reconciliation().reconcile(ledgerCode)).balanced());

        Row outboxRow = await(constrainedPool.preparedQuery(
                "SELECT topic, biz_key, status, trace_id FROM sys_outbox_event WHERE id = ?")
                .execute(Tuple.of(committed.outboxId()))).iterator().next();
        assertEquals(commitTopic, outboxRow.getString("topic"));
        assertEquals(commitBizKey, outboxRow.getString("biz_key"));
        assertEquals("PENDING", outboxRow.getString("status"));
        assertEquals("trace-commit-1", outboxRow.getString("trace_id"));

        // 2. Cross-table atomic rollback: write hold + posting + outbox, then fail inside outer transaction.
        Account walletBeforeRollback = await(ledger.accounts().getAccount(ledgerCode, wallet.id()));
        Account merchantBeforeRollback = await(ledger.accounts().getAccount(ledgerCode, merchant.id()));
        long txCountBefore = countWhere("ledger_tx", "ledger_code = ?", ledgerCode);
        long entryCountBefore = countWhere("ledger_entry", "ledger_code = ?", ledgerCode);
        long holdCountBefore = countWhere("ledger_hold", "ledger_code = ?", ledgerCode);
        String rollbackBizKey = "order:rollback:1";

        Throwable rollbackError = assertThrows(Exception.class, () -> await(constrainedPool.withTransaction(conn -> {
            LedgerFacade bound = ledger.withConnection(conn);
            return bound.holds().createHold(new CreateHoldCommand(
                            ledgerCode, "hold-rollback-1", wallet.id(), ASSET, 50L, holdExpiry,
                            "ORDER", "O-101", "will rollback", null))
                    .compose(ignored -> bound.posting().postTransaction(new PostTxCommand(
                            ledgerCode, "post-rollback-1", TxType.TRANSFER,
                            List.of(
                                    new EntryCommand(wallet.id(), ASSET, Direction.DEBIT, 40L),
                                    new EntryCommand(merchant.id(), ASSET, Direction.CREDIT, 40L)),
                            "ORDER", "O-101", "will rollback", null, "p0-test")))
                    .compose(ignored -> outbox.append(conn, OutboxPublishRequest.immediate(
                            commitTopic, rollbackBizKey, new JsonObject().put("orderId", "O-101"), "trace-rb-1")))
                    .compose(ignored -> Future.<Void>failedFuture(new IllegalStateException("simulated business failure")));
        })));
        assertTrue(rollbackError.getCause().getMessage().contains("simulated business failure"));

        Account walletAfterRollback = await(ledger.accounts().getAccount(ledgerCode, wallet.id()));
        Account merchantAfterRollback = await(ledger.accounts().getAccount(ledgerCode, merchant.id()));
        assertEquals(walletBeforeRollback.balance(), walletAfterRollback.balance());
        assertEquals(walletBeforeRollback.frozen(), walletAfterRollback.frozen());
        assertEquals(walletBeforeRollback.version(), walletAfterRollback.version());
        assertEquals(merchantBeforeRollback.balance(), merchantAfterRollback.balance());
        assertEquals(merchantBeforeRollback.version(), merchantAfterRollback.version());
        assertEquals(txCountBefore, countWhere("ledger_tx", "ledger_code = ?", ledgerCode));
        assertEquals(entryCountBefore, countWhere("ledger_entry", "ledger_code = ?", ledgerCode));
        assertEquals(holdCountBefore, countWhere("ledger_hold", "ledger_code = ?", ledgerCode));
        assertEquals(0L, countWhere("sys_outbox_event", "biz_key = ?", rollbackBizKey));

        // 3. Constrained pool (MYSQL_POOL_SIZE=2) deadlock check: hold both connections in concurrent transactions.
        Promise<Void> startGate = Promise.promise();
        Future<Posting> txA = startGate.future().compose(ignored -> constrainedPool.withTransaction(conn ->
                ledger.withConnection(conn).posting().postTransaction(new PostTxCommand(
                        ledgerCode, "pool2-a", TxType.TRANSFER,
                        List.of(
                                new EntryCommand(wallet.id(), ASSET, Direction.DEBIT, 10L),
                                new EntryCommand(merchant.id(), ASSET, Direction.CREDIT, 10L)),
                        "ORDER", "P2-A", null, null, "p0-test"))));
        Future<Posting> txB = startGate.future().compose(ignored -> constrainedPool.withTransaction(conn ->
                ledger.withConnection(conn).posting().postTransaction(new PostTxCommand(
                        ledgerCode, "pool2-b", TxType.TRANSFER,
                        List.of(
                                new EntryCommand(wallet.id(), ASSET, Direction.DEBIT, 10L),
                                new EntryCommand(merchant.id(), ASSET, Direction.CREDIT, 10L)),
                        "ORDER", "P2-B", null, null, "p0-test"))));
        startGate.complete();
        await(Future.all(txA, txB));
        assertEquals(400L, await(ledger.accounts().getAccount(ledgerCode, wallet.id())).balance());
        assertEquals(100L, await(ledger.accounts().getAccount(ledgerCode, merchant.id())).balance());
        assertTrue(await(ledger.reconciliation().reconcile(ledgerCode)).balanced());
    }

    @Test
    void outboxConcurrentSkipLockedDelayedLeaseRecoveryIdempotencyAndDeadLetter() throws Exception {
        String topic = "p0.outbox." + UUID.randomUUID().toString().substring(0, 8);
        Instant dueAt = Instant.now().minusSeconds(1);

        // 1. Insert 20 due PENDING events + verify appendIfAbsent idempotency.
        List<Long> insertedIds = new ArrayList<>(20);
        await(constrainedPool.withTransaction(conn -> {
            Future<Void> chain = Future.succeededFuture();
            for (int i = 0; i < 20; i++) {
                int idx = i;
                chain = chain.compose(ignored -> outbox.append(conn, new OutboxPublishRequest(
                        topic, "batch-" + idx, new JsonObject().put("seq", idx), dueAt, 3, "trace-" + idx))
                        .map(id -> {
                            insertedIds.add(id);
                            return null;
                        }));
            }
            return chain;
        }));
        assertEquals(20, insertedIds.size());

        boolean duplicateInserted = await(constrainedPool.withTransaction(conn ->
                outbox.appendIfAbsent(conn, new OutboxPublishRequest(
                        topic, "batch-0", new JsonObject().put("seq", 999), dueAt, 3, "trace-dup"))));
        assertFalse(duplicateInserted);
        boolean freshInserted = await(constrainedPool.withTransaction(conn ->
                outbox.appendIfAbsent(conn, new OutboxPublishRequest(
                        topic, "batch-extra-idempotent", new JsonObject().put("seq", 20), dueAt, 3, "trace-20"))));
        assertTrue(freshInserted);
        // Remove the extra event so the concurrent claim check sees exactly the 20 events.
        await(constrainedPool.preparedQuery("DELETE FROM sys_outbox_event WHERE topic = ? AND biz_key = ?")
                .execute(Tuple.of(topic, "batch-extra-idempotent")));

        // Concurrently claim with 4 distinct lockOwners (batchSize=5 each -> 20 unique events, zero overlap).
        Promise<Void> claimGate = Promise.promise();
        List<Future<List<OutboxEvent>>> workers = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            String owner = "worker-" + w;
            workers.add(claimGate.future().compose(ignored ->
                    outbox.claimBatch(List.of(topic), 5, owner, Duration.ofSeconds(30))));
        }
        claimGate.complete();
        await(Future.all(workers));

        Set<Long> claimedIds = new HashSet<>();
        List<Integer> workerCounts = new ArrayList<>();
        int totalClaimed = 0;
        for (Future<List<OutboxEvent>> worker : workers) {
            List<OutboxEvent> batch = worker.result();
            workerCounts.add(batch.size());
            totalClaimed += batch.size();
            for (OutboxEvent event : batch) {
                assertTrue(claimedIds.add(event.id()), "Duplicate event claimed: " + event.id());
            }
        }
        assertEquals(20, totalClaimed, "workerCounts=" + workerCounts);
        assertEquals(Set.copyOf(insertedIds), claimedIds);
        assertTrue(await(outbox.claimBatch(List.of(topic), 10, "worker-check", Duration.ofSeconds(30))).isEmpty());

        // Mark 19 events DONE; keep 1 event leased by worker-0 to test lease expiry recovery.
        Long crashEventId = workers.getFirst().result().getFirst().id();
        for (int w = 0; w < 4; w++) {
            String owner = "worker-" + w;
            for (OutboxEvent event : workers.get(w).result()) {
                if (event.id() != crashEventId) {
                    await(outbox.markDone(event.id(), owner));
                }
            }
        }

        // 2. Delayed event in the future must not be claimed early.
        String delayTopic = topic + ".delay";
        long delayedId = await(constrainedPool.withTransaction(conn -> outbox.append(conn,
                OutboxPublishRequest.delayed(delayTopic, "delayed-1", new JsonObject().put("d", 1),
                        Duration.ofSeconds(120), "trace-delay"))));
        assertTrue(await(outbox.claimBatch(List.of(delayTopic), 10, "worker-delay", Duration.ofSeconds(30))).isEmpty());

        // Lease expiry recovery: move locked_until into the past to simulate crashed owner, then reclaim & mark DONE.
        await(constrainedPool.preparedQuery(
                "UPDATE sys_outbox_event SET locked_until = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND WHERE id = ?")
                .execute(Tuple.of(crashEventId)));
        List<OutboxEvent> recovered = await(outbox.claimBatch(List.of(topic), 10, "worker-recovery", Duration.ofSeconds(30)));
        assertEquals(1, recovered.size());
        assertEquals(crashEventId, recovered.getFirst().id());
        await(outbox.markDone(crashEventId, "worker-recovery"));
        assertEquals("DONE", statusOf(crashEventId));
        assertEquals(1L, countWhere("sys_outbox_event", "id = ? AND lock_owner IS NULL AND locked_until IS NULL", crashEventId));
        assertEquals("PENDING", statusOf(delayedId));

        // 3. Consecutive failures via OutboxDispatcher reaching max_retries -> DEAD with last_error persisted.
        String dlqTopic = topic + ".dlq";
        long dlqId = await(constrainedPool.withTransaction(conn -> outbox.append(conn, new OutboxPublishRequest(
                dlqTopic, "dlq-1", new JsonObject().put("attempt", "fail"), dueAt, 2, "trace-dlq"))));

        AtomicInteger attempts = new AtomicInteger(0);
        CountDownLatch firstFailLatch = new CountDownLatch(1);
        CountDownLatch deadLatch = new CountDownLatch(1);
        OutboxHandler failingHandler = event -> {
            int n = attempts.incrementAndGet();
            if (n == 1) {
                vertxSignal(firstFailLatch);
            } else if (n >= 2) {
                vertxSignal(deadLatch);
            }
            return Future.failedFuture(new IllegalStateException("downstream error #" + n));
        };
        OutboxDispatcher dispatcher = new OutboxDispatcher(
                env.vertx, outbox, Map.of(dlqTopic, failingHandler), 30L, 10, Duration.ofSeconds(30));
        dispatcher.start();
        try {
            assertTrue(firstFailLatch.await(5, TimeUnit.SECONDS));
            // Wait until first markFailed has updated retry_count to 1 in MySQL.
            waitUntil(() -> retryCountOf(dlqId) == 1);
            assertEquals("PENDING", statusOf(dlqId));
            // Fast-forward backoff window so the next poll immediately picks up retry #2.
            await(constrainedPool.preparedQuery(
                    "UPDATE sys_outbox_event SET available_at = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND WHERE id = ?")
                    .execute(Tuple.of(dlqId)));

            assertTrue(deadLatch.await(5, TimeUnit.SECONDS));
            waitUntil(() -> "DEAD".equals(statusOf(dlqId)));
        } finally {
            await(dispatcher.stop());
        }

        Row deadRow = await(constrainedPool.preparedQuery(
                "SELECT status, retry_count, max_retries, lock_owner, locked_until, last_error FROM sys_outbox_event WHERE id = ?")
                .execute(Tuple.of(dlqId))).iterator().next();
        assertEquals("DEAD", deadRow.getString("status"));
        assertEquals(2, deadRow.getInteger("retry_count"));
        assertEquals(2, deadRow.getInteger("max_retries"));
        assertNull(deadRow.getString("lock_owner"));
        assertNull(deadRow.getValue("locked_until"));
        assertTrue(deadRow.getString("last_error").contains("downstream error #2"));
    }

    private void vertxSignal(CountDownLatch latch) {
        env.vertx.setTimer(1, ignored -> latch.countDown());
    }

    private void waitUntil(Check condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.ok()) {
                return;
            }
            Thread.sleep(25);
        }
        fail("Condition was not satisfied within timeout");
    }

    @FunctionalInterface
    private interface Check {
        boolean ok() throws Exception;
    }

    private String statusOf(long id) throws Exception {
        return await(constrainedPool.preparedQuery("SELECT status FROM sys_outbox_event WHERE id = ?")
                .execute(Tuple.of(id))).iterator().next().getString("status");
    }

    private int retryCountOf(long id) throws Exception {
        return await(constrainedPool.preparedQuery("SELECT retry_count FROM sys_outbox_event WHERE id = ?")
                .execute(Tuple.of(id))).iterator().next().getInteger("retry_count");
    }

    private long countWhere(String table, String where, Object... args) throws Exception {
        return await(constrainedPool.preparedQuery("SELECT COUNT(*) FROM " + table + " WHERE " + where)
                .execute(Tuple.wrap(args))).iterator().next().getLong(0);
    }
}
