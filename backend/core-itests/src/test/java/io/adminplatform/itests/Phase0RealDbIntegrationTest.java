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
        // Simulate an existing V001..V011 database upgrading through V012..V014, then check SchemaBaseline.
        env.provisionThrough(11);
        env.migrate(12, true);
        env.migrate(13, true);
        env.migrate(14, true);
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

    @Test
    void outboxHighConcurrencyClaimHasZeroDeadlocksAndNoDuplicates() throws Exception {
        String topic = "p0.outbox.hc." + UUID.randomUUID().toString().substring(0, 8);
        Instant dueAt = Instant.now().minusSeconds(2);
        int totalEvents = 60;

        List<Long> insertedIds = new ArrayList<>(totalEvents);
        await(constrainedPool.withTransaction(conn -> {
            Future<Void> chain = Future.succeededFuture();
            for (int i = 0; i < totalEvents; i++) {
                int idx = i;
                chain = chain.compose(ignored -> outbox.append(conn, new OutboxPublishRequest(
                        topic, "hc-" + idx, new JsonObject().put("seq", idx), dueAt, 3, "trace-hc-" + idx))
                        .map(id -> {
                            insertedIds.add(id);
                            return null;
                        }));
            }
            return chain;
        }), 30);
        assertEquals(totalEvents, insertedIds.size());

        Promise<Void> startGate = Promise.promise();
        int workerCount = 8;
        List<Future<List<Long>>> workerFutures = new ArrayList<>(workerCount);
        for (int w = 0; w < workerCount; w++) {
            String owner = "hc-worker-" + w;
            workerFutures.add(startGate.future().compose(ignored -> drainTopic(topic, owner, 5)));
        }
        startGate.complete();
        await(Future.all(workerFutures), 45);

        List<Long> allClaimed = new ArrayList<>(totalEvents);
        for (Future<List<Long>> workerFuture : workerFutures) {
            allClaimed.addAll(workerFuture.result());
        }
        assertEquals(totalEvents, allClaimed.size());
        Set<Long> uniqueClaimed = new HashSet<>(allClaimed);
        assertEquals(totalEvents, uniqueClaimed.size());
        assertEquals(Set.copyOf(insertedIds), uniqueClaimed);
        assertTrue(await(outbox.claimBatch(List.of(topic), 10, "hc-check", Duration.ofSeconds(30))).isEmpty());
    }

    @Test
    void outboxConcurrentReadWriteWithLeasedAndDelayedEventsDoesNotDeadlock() throws Exception {
        String topic = "p0.outbox.rw." + UUID.randomUUID().toString().substring(0, 8);
        Instant dueAt = Instant.now().minusSeconds(2);

        // 1. Seed 15 events and lease them so locked_until > now rows coexist on the same topic.
        List<Long> leasedSeedIds = new ArrayList<>(15);
        await(constrainedPool.withTransaction(conn -> {
            Future<Void> chain = Future.succeededFuture();
            for (int i = 0; i < 15; i++) {
                int idx = i;
                chain = chain.compose(ignored -> outbox.append(conn, new OutboxPublishRequest(
                        topic, "leased-" + idx, new JsonObject().put("k", idx), dueAt, 3, "trace-l-" + idx))
                        .map(id -> {
                            leasedSeedIds.add(id);
                            return null;
                        }));
            }
            return chain;
        }), 30);
        List<OutboxEvent> preLeased = await(outbox.claimBatch(List.of(topic), 20, "pre-leased-owner", Duration.ofMinutes(5)));
        assertEquals(15, preLeased.size());
        Set<Long> preLeasedIds = Set.copyOf(leasedSeedIds);

        // 2. Seed 15 future delayed events (available_at > now) and 20 initial due events.
        List<Long> delayedIds = new ArrayList<>(15);
        List<Long> initialDueIds = new ArrayList<>(20);
        await(constrainedPool.withTransaction(conn -> {
            Future<Void> chain = Future.succeededFuture();
            for (int i = 0; i < 15; i++) {
                int idx = i;
                chain = chain.compose(ignored -> outbox.append(conn, OutboxPublishRequest.delayed(
                        topic, "delayed-" + idx, new JsonObject().put("d", idx), Duration.ofMinutes(5), "trace-d-" + idx))
                        .map(id -> {
                            delayedIds.add(id);
                            return null;
                        }));
            }
            for (int i = 0; i < 20; i++) {
                int idx = i;
                chain = chain.compose(ignored -> outbox.append(conn, new OutboxPublishRequest(
                        topic, "due-init-" + idx, new JsonObject().put("i", idx), dueAt, 3, "trace-i-" + idx))
                        .map(id -> {
                            initialDueIds.add(id);
                            return null;
                        }));
            }
            return chain;
        }), 30);

        // 3. Concurrently run 6 polling workers + 4 writers publishing 32 new due events.
        Promise<Void> startGate = Promise.promise();
        List<Future<List<Long>>> writerFutures = new ArrayList<>(4);
        for (int w = 0; w < 4; w++) {
            int writerIdx = w;
            writerFutures.add(startGate.future().compose(ignored -> {
                List<Long> written = new ArrayList<>(8);
                Future<Void> seq = Future.succeededFuture();
                for (int j = 0; j < 8; j++) {
                    int eventIdx = j;
                    seq = seq.compose(v -> constrainedPool.withTransaction(conn -> outbox.append(conn,
                            new OutboxPublishRequest(topic, "due-rw-" + writerIdx + "-" + eventIdx,
                                    new JsonObject().put("w", writerIdx).put("j", eventIdx),
                                    dueAt, 3, "trace-rw-" + writerIdx + "-" + eventIdx)))
                            .map(id -> {
                                written.add(id);
                                return null;
                            }));
                }
                return seq.map(v -> written);
            }));
        }

        List<Future<List<Long>>> pollerFutures = new ArrayList<>(6);
        for (int p = 0; p < 6; p++) {
            String owner = "rw-worker-" + p;
            pollerFutures.add(startGate.future().compose(ignored -> drainTopic(topic, owner, 5)));
        }

        startGate.complete();
        await(Future.all(writerFutures), 45);
        await(Future.all(pollerFutures), 45);

        // Drain any due events written right as pollers saw an empty batch.
        List<Long> residualClaimed = await(drainTopic(topic, "rw-drain-final", 10), 30);

        Set<Long> expectedDueIds = new HashSet<>(initialDueIds);
        for (Future<List<Long>> wf : writerFutures) {
            expectedDueIds.addAll(wf.result());
        }
        assertEquals(52, expectedDueIds.size());

        List<Long> claimedDuringRun = new ArrayList<>(residualClaimed);
        for (Future<List<Long>> pf : pollerFutures) {
            claimedDuringRun.addAll(pf.result());
        }
        assertEquals(52, claimedDuringRun.size());
        Set<Long> uniqueClaimed = new HashSet<>(claimedDuringRun);
        assertEquals(expectedDueIds, uniqueClaimed);
        for (Long id : uniqueClaimed) {
            assertFalse(preLeasedIds.contains(id), "Pre-leased event claimed early: " + id);
            assertFalse(delayedIds.contains(id), "Delayed event claimed early: " + id);
        }
    }

    @Test
    void outboxHardening1062InTxLeaseFencingUtf8mb4ReleaseLeasesMultiTopicAndGracefulStop() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String topic = "p0.harden." + suffix;

        // 1. appendIfAbsent hitting 1062 inside outer withTransaction must NOT abort the outer transaction.
        boolean firstInserted = await(constrainedPool.withTransaction(conn -> outbox.appendIfAbsent(conn,
                OutboxPublishRequest.immediate(topic, "dup-key", new JsonObject().put("v", 1), "trace-1"))));
        assertTrue(firstInserted);
        String bizKeyAfterDup = "after-dup-" + suffix;
        Boolean txCommitted = await(constrainedPool.withTransaction(conn -> outbox.appendIfAbsent(conn,
                        OutboxPublishRequest.immediate(topic, "dup-key", new JsonObject().put("v", 2), "trace-2"))
                .compose(inserted -> {
                    assertFalse(inserted);
                    return outbox.append(conn, OutboxPublishRequest.immediate(
                            topic, bizKeyAfterDup, new JsonObject().put("afterDup", true), "trace-3"));
                })
                .map(id -> id > 0)));
        assertTrue(txCommitted);
        assertEquals(1L, countWhere("sys_outbox_event", "topic = ? AND biz_key = ?", topic, bizKeyAfterDup));

        // 2. Lease fencing: after expiry & takeover by ownerB, stale ownerA markDone/markFailed return false.
        String fenceTopic = "p0.fence." + suffix;
        long fenceId = await(constrainedPool.withTransaction(conn -> outbox.append(conn,
                OutboxPublishRequest.immediate(fenceTopic, "fence-1", new JsonObject().put("f", 1), "trace-f"))));
        List<OutboxEvent> claimedA = await(outbox.claimBatch(List.of(fenceTopic), 5, "owner-A", Duration.ofSeconds(30)));
        assertEquals(1, claimedA.size());
        assertEquals(fenceId, claimedA.getFirst().id());

        // Expire owner-A lease and let owner-B take over.
        await(constrainedPool.preparedQuery(
                "UPDATE sys_outbox_event SET locked_until = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND WHERE id = ?")
                .execute(Tuple.of(fenceId)));
        List<OutboxEvent> claimedB = await(outbox.claimBatch(List.of(fenceTopic), 5, "owner-B", Duration.ofSeconds(60)));
        assertEquals(1, claimedB.size());
        assertEquals(fenceId, claimedB.getFirst().id());

        boolean staleDone = await(outbox.markDone(fenceId, "owner-A"));
        assertFalse(staleDone);
        boolean staleFail = await(outbox.markFailed(fenceId, "owner-A", "stale failure", Duration.ofSeconds(5), false));
        assertFalse(staleFail);
        assertEquals("PENDING", statusOf(fenceId));

        // 3. 4-byte Emoji error exceeding 512 chars persists cleanly to utf8mb4 without error.
        String emojiError = "e".repeat(511) + "\uD83D\uDE80" + "\uD840\uDC00" + "overflow";
        boolean emojiMarked = await(outbox.markFailed(fenceId, "owner-B", emojiError, Duration.ofSeconds(1), false));
        assertTrue(emojiMarked);
        Row failedRow = await(constrainedPool.preparedQuery(
                "SELECT last_error, retry_count FROM sys_outbox_event WHERE id = ?")
                .execute(Tuple.of(fenceId))).iterator().next();
        String storedError = failedRow.getString("last_error");
        assertEquals(512, storedError.codePointCount(0, storedError.length()));
        assertEquals("e".repeat(511) + "\uD83D\uDE80", storedError);
        assertEquals(1, failedRow.getInteger("retry_count"));

        // 4. releaseLeases only releases PENDING events owned by the caller.
        String relTopic = "p0.rel." + suffix;
        List<Long> relIds = new ArrayList<>();
        await(constrainedPool.withTransaction(conn -> {
            Future<Void> chain = Future.succeededFuture();
            for (int i = 0; i < 3; i++) {
                int idx = i;
                chain = chain.compose(v -> outbox.append(conn, OutboxPublishRequest.immediate(
                                relTopic, "rel-" + idx, new JsonObject().put("i", idx)))
                        .map(id -> {
                            relIds.add(id);
                            return null;
                        }));
            }
            return chain;
        }));
        List<OutboxEvent> relBatch = await(outbox.claimBatch(List.of(relTopic), 10, "rel-owner-1", Duration.ofMinutes(5)));
        assertEquals(3, relBatch.size());
        // Mark relIds[0] DONE, reassign relIds[1] to rel-owner-2, leave relIds[2] leased by rel-owner-1.
        boolean relDone = await(outbox.markDone(relIds.get(0), "rel-owner-1"));
        assertTrue(relDone);
        await(constrainedPool.preparedQuery("UPDATE sys_outbox_event SET lock_owner = ? WHERE id = ?")
                .execute(Tuple.of("rel-owner-2", relIds.get(1))));
        int releasedCount = await(outbox.releaseLeases(relIds, "rel-owner-1"));
        assertEquals(1, releasedCount);
        assertEquals("DONE", statusOf(relIds.get(0)));
        List<OutboxEvent> reclaimed = await(outbox.claimBatch(List.of(relTopic), 10, "rel-owner-3", Duration.ofSeconds(30)));
        assertEquals(List.of(relIds.get(2)), reclaimed.stream().map(OutboxEvent::id).toList());

        // 5. Multi-topic (3 topics) concurrent claimBatch has zero duplicates and zero deadlocks.
        List<String> multiTopics = List.of("p0.mt.a." + suffix, "p0.mt.b." + suffix, "p0.mt.c." + suffix);
        Set<Long> multiInserted = new HashSet<>();
        await(constrainedPool.withTransaction(conn -> {
            Future<Void> chain = Future.succeededFuture();
            for (String mt : multiTopics) {
                for (int i = 0; i < 6; i++) {
                    int idx = i;
                    chain = chain.compose(v -> outbox.append(conn, OutboxPublishRequest.immediate(
                                    mt, "k-" + idx, new JsonObject().put("t", mt).put("i", idx)))
                            .map(id -> {
                                multiInserted.add(id);
                                return null;
                            }));
                }
            }
            return chain;
        }));
        Promise<Void> mtGate = Promise.promise();
        List<Future<List<OutboxEvent>>> mtWorkers = new ArrayList<>();
        for (int w = 0; w < 6; w++) {
            String owner = "mt-worker-" + w;
            mtWorkers.add(mtGate.future().compose(ignored ->
                    outbox.claimBatch(multiTopics, 3, owner, Duration.ofSeconds(30))));
        }
        mtGate.complete();
        await(Future.all(mtWorkers));
        Set<Long> mtClaimed = new HashSet<>();
        int mtTotal = 0;
        for (Future<List<OutboxEvent>> wf : mtWorkers) {
            for (OutboxEvent e : wf.result()) {
                mtTotal++;
                assertTrue(mtClaimed.add(e.id()), "Duplicate multi-topic event claimed: " + e.id());
            }
        }
        assertEquals(18, mtTotal);
        assertEquals(multiInserted, mtClaimed);

        // 6. Graceful shutdown mid-batch releases unexecuted leases for immediate takeover by another owner.
        String stopTopic = "p0.stop." + suffix;
        List<Long> stopIds = new ArrayList<>();
        await(constrainedPool.withTransaction(conn -> {
            Future<Void> chain = Future.succeededFuture();
            for (int i = 0; i < 3; i++) {
                int idx = i;
                chain = chain.compose(v -> outbox.append(conn, OutboxPublishRequest.immediate(
                                stopTopic, "stop-" + idx, new JsonObject().put("i", idx)))
                        .map(id -> {
                            stopIds.add(id);
                            return null;
                        }));
            }
            return chain;
        }));
        CountDownLatch firstStarted = new CountDownLatch(1);
        Promise<Void> firstFinish = Promise.promise();
        AtomicInteger handledCount = new AtomicInteger(0);
        OutboxHandler slowFirstHandler = event -> {
            if (handledCount.incrementAndGet() == 1) {
                firstStarted.countDown();
                return firstFinish.future();
            }
            return Future.succeededFuture();
        };
        OutboxDispatcher stoppingDispatcher = new OutboxDispatcher(
                env.vertx, outbox, Map.of(stopTopic, slowFirstHandler),
                20L, 10, Duration.ofMinutes(5), Duration.ofSeconds(10));
        stoppingDispatcher.start();
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
        Future<Void> stopFuture = stoppingDispatcher.stop();
        firstFinish.complete();
        await(stopFuture);
        assertEquals(1, handledCount.get());

        // The remaining 2 events must be immediately claimable by another owner without waiting for the 5-minute lease.
        List<OutboxEvent> takeover = await(outbox.claimBatch(List.of(stopTopic), 10, "takeover-owner", Duration.ofSeconds(30)));
        assertEquals(2, takeover.size());
        for (OutboxEvent event : takeover) {
            boolean marked = await(outbox.markDone(event.id(), "takeover-owner"));
            assertTrue(marked);
        }
        for (Long id : stopIds) {
            assertEquals("DONE", statusOf(id));
        }
    }

    private Future<List<Long>> drainTopic(String topic, String lockOwner, int batchSize) {
        var collected = new ArrayList<Long>();
        return drainTopicStep(topic, lockOwner, batchSize, collected);
    }

    private Future<List<Long>> drainTopicStep(String topic, String lockOwner, int batchSize, List<Long> collected) {
        return outbox.claimBatch(List.of(topic), batchSize, lockOwner, Duration.ofSeconds(30))
                .compose(batch -> {
                    if (batch.isEmpty()) {
                        return Future.succeededFuture(List.copyOf(collected));
                    }
                    for (OutboxEvent event : batch) {
                        collected.add(event.id());
                    }
                    return drainTopicStep(topic, lockOwner, batchSize, collected);
                });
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
