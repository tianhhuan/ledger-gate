package io.adminplatform.itests;

import io.adminplatform.extension.gateway.GwLedgerBridge;
import io.adminplatform.extension.gateway.GwSpendCacheRehydrator;
import io.ledger.core.LedgerFacade;
import io.ledger.core.command.CreateAccountCommand;
import io.ledger.core.command.EntryCommand;
import io.ledger.core.command.PostTxCommand;
import io.ledger.core.model.AccountType;
import io.ledger.core.model.Direction;
import io.ledger.core.model.OverdraftPolicy;
import io.ledger.core.model.TxType;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Request;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

final class GatewayKeyPerfOptimizationHttpTest {
    @Test
    void verifiesIndexesDeptLimitsAndBatchKeySpend(@TempDir Path artifacts) throws Exception {
        TestEnvironment.requireServices();
        try (var env = new TestEnvironment(artifacts)) {
            env.provisionThrough(16);

            // 1. Verify V016 covering indexes exist on gw_usage_log and gw_media_job
            assertEquals("1", env.sqlString("""
                    SELECT COUNT(*) FROM information_schema.STATISTICS
                    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='gw_usage_log'
                      AND INDEX_NAME='idx_gw_usage_key_created_billed' AND SEQ_IN_INDEX=1 AND COLUMN_NAME='virtual_key_id'
                    """));
            assertEquals("1", env.sqlString("""
                    SELECT COUNT(*) FROM information_schema.STATISTICS
                    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='gw_media_job'
                      AND INDEX_NAME='idx_gw_job_key_created_billed' AND SEQ_IN_INDEX=1 AND COLUMN_NAME='virtual_key_id'
                    """));

            // 2. Verify GwLedgerBridge.getDeptMonthlyLimits matches getDeptMonthlySnapshot().budgetLimitNanoUsd()
            var ledger = new LedgerFacade(env.setup);
            var bridge = new GwLedgerBridge(ledger);
            await(bridge.initialize());
            YearMonth month = YearMonth.now(ZoneOffset.UTC);
            long deptId = 9001L;
            long emptyDeptId = 9002L;
            await(bridge.grantDept(deptId, month, 5_000_000L, "test-grant-1"));
            await(bridge.grantDept(deptId, month, 2_500_000L, "test-grant-2"));
            var deptAcct = await(bridge.deptBudget(deptId, month));
            var revenueAcct = await(ledger.accounts().createOrGetAccount(new CreateAccountCommand(
                    GwLedgerBridge.LEDGER, "SYS:INTERNAL_REVENUE", "内部收入", GwLedgerBridge.ASSET,
                    AccountType.REVENUE, Direction.CREDIT, null, null, OverdraftPolicy.ALLOW, new JsonObject())));
            await(ledger.posting().postTransaction(new PostTxCommand(
                    GwLedgerBridge.LEDGER, "test-consume-1", TxType.CONSUME,
                    List.of(new EntryCommand(deptAcct.id(), GwLedgerBridge.ASSET, Direction.DEBIT, 1_000_000L),
                            new EntryCommand(revenueAcct.id(), GwLedgerBridge.ASSET, Direction.CREDIT, 1_000_000L)),
                    "GW_USAGE", "1", "consume", new JsonObject(), "test")));

            var snapshot = await(bridge.getDeptMonthlySnapshot(deptId, month));
            var batchLimits = await(bridge.getDeptMonthlyLimits(env.setup, List.of(deptId, emptyDeptId), month));
            assertEquals(snapshot.budgetLimitNanoUsd(), batchLimits.get(deptId));
            assertEquals("0", batchLimits.get(emptyDeptId));

            // 3. Verify GwSpendCacheRehydrator.ensureKeySpends handles mixed usage + unused keys and caches "0"
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            await(env.setup.preparedQuery("""
                    INSERT INTO gw_usage_log
                        (request_id, virtual_key_id, owner_user_id, dept_id, route_type, inbound_protocol,
                         upstream_protocol, model_code, upstream_model, status_code, billed_nano_usd, created_at)
                    VALUES ('req-batch-1', 701, 1, 1, 'CHAT', 'OPENAI', 'OPENAI', 'gpt-4o', 'gpt-4o', 200, 12345, ?)
                    """).execute(Tuple.of(now)));
            await(env.setup.preparedQuery("""
                    INSERT INTO gw_media_job
                        (job_id, virtual_key_id, owner_user_id, dept_id, route_id, provider_id, route_type,
                         inbound_protocol, upstream_protocol, model_code, upstream_model, status, spec_json,
                         billed_nano_usd, content_storage_mode, created_at, updated_at)
                    VALUES ('job-batch-1', 701, 1, 1, 1, 1, 'IMAGE', 'OPENAI', 'OPENAI', 'dall-e-3', 'dall-e-3',
                            'SUCCEEDED', '{}', 6789, 'LOCAL_CACHE', ?, ?)
                    """).execute(Tuple.of(now, now)));

            var rehydrator = new GwSpendCacheRehydrator(env.setup, env.redis, env.prefix, bridge);
            var spends = await(rehydrator.ensureKeySpends(List.of(701L, 702L), month));
            assertEquals("19134", spends.get(701L).currentMonthUsedNanoUsd());
            assertEquals("19134", spends.get(701L).totalUsedNanoUsd());
            assertEquals("0", spends.get(702L).currentMonthUsedNanoUsd());
            assertEquals("0", spends.get(702L).totalUsedNanoUsd());

            // Verify Redis cached "0" for unused key 702 so future list calls do not hit MySQL
            String totalKey702 = env.prefix + "gw:spend:key:702:total";
            var cached = await(env.redis.send(Request.cmd(Command.GET).arg(totalKey702)));
            assertNotNull(cached);
            assertEquals("0", cached.toString());
        }
    }
}
