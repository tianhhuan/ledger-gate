package io.adminplatform.itests;

import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

final class GatewayMigrationsTest {
    @Test void recordsAllVersionsAndReplaysGatewaySqlOnMySql8(@TempDir Path artifacts) throws Exception {
        TestEnvironment.requireServices();
        try (var env = new TestEnvironment(artifacts)) {
            assertTrue(env.sqlVersion().startsWith("8."));
            env.provisionThrough(6);
            assertEquals("NO", column(env, "gw_virtual_key", "rpm_limit").getString("IS_NULLABLE"));
            assertEquals("NO", column(env, "gw_model_route", "default_max_tokens").getString("IS_NULLABLE"));
            assertEquals(128L, column(env, "gw_route_target", "upstream_model").getLong("CHARACTER_MAXIMUM_LENGTH"));
            env.migrate(7, true);
            env.migrate(8, true);
            env.migrate(9, true);
            await(env.setup.query("""
                    INSERT INTO gw_virtual_key
                        (name, key_type, key_hash, key_prefix, owner_user_id, dept_id, allowed_models_json, created_at, updated_at)
                    VALUES ('V009 key', 'PERSONAL', SHA2('v009-test-key', 256), 'test', 1, 1, JSON_ARRAY(), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                    """).execute());
            env.migrate(10, true);
            env.migrate(11, true);
            assertModuleBackfill(env);
            env.migrate(12, true);
            env.migrate(13, true);
            env.migrate(14, true);
            env.migrate(15, true);
            env.migrate(16, true);
            env.migrate(17, true);
            for (String field : List.of("failure_stage", "upstream_status", "diagnostics_json", "diagnostics_created_at")) {
                assertEquals("YES", column(env, "gw_usage_log", field).getString("IS_NULLABLE"));
            }

            var expected = new ArrayList<JsonObject>();
            Path root = ContractTest.root();
            try (var files = Files.list(root.resolve("db/migrations"))) {
                for (Path file : files.filter(path -> path.getFileName().toString().matches("V[0-9]{3}__.*\\.sql")).sorted().toList()) {
                    String filename = file.getFileName().toString();
                    expected.add(new JsonObject().put("module", "legacy")
                            .put("version", filename.substring(0, 4))
                            .put("description", filename.substring(6, filename.length() - 4).replace('_', ' '))
                            .put("checksum", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))));
                }
            }
            assertEquals(17, expected.size());
            assertEquals(expected, history(env));

            // Take a snapshot after changing the seed data to ensure replay preserves operator edits.
            await(env.setup.query("UPDATE gw_dept_quota_policy SET self_key_max_rpm=13 WHERE dept_id=0").execute());
            var seedBefore = seeds(env);
            for (int version = 5; version <= 9; version++) env.migrate(version, false);
            env.migrate(11, false);
            assertModuleBackfill(env);
            assertEquals(expected, history(env));
            assertEquals(seedBefore, seeds(env));

            var spec = new JsonObject(new Yaml().<java.util.Map<String, Object>>load(Files.readString(root.resolve("contracts/openapi.yaml"))));
            assertEquals("1.8.0", spec.getJsonObject("info").getString("version"));
            var schemas = spec.getJsonObject("components").getJsonObject("schemas");
            int targetLength = schemas.getJsonObject("GwRouteTargetWrite").getJsonObject("properties")
                    .getJsonObject("upstreamModel").getInteger("maxLength");
            Row upstreamModel = column(env, "gw_route_target", "upstream_model");
            assertEquals((long) targetLength, upstreamModel.getLong("CHARACTER_MAXIMUM_LENGTH"));
            assertEquals("NO", upstreamModel.getString("IS_NULLABLE"));
            assertEquals("YES", column(env, "gw_model_route", "default_max_tokens").getString("IS_NULLABLE"));
            for (String field : List.of("rpm_limit", "tpm_limit", "max_concurrent_jobs", "monthly_quota_nano_usd", "total_quota_nano_usd")) {
                assertEquals("YES", column(env, "gw_virtual_key", field).getString("IS_NULLABLE"), field);
            }
            for (String table : List.of("gw_project", "gw_alert_rule", "gw_alert_event", "gw_reconcile_run")) {
                assertEquals("1", env.sqlString("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='" + table + "'"), table);
            }
            assertEquals("NO", column(env, "gw_virtual_key", "project_code").getString("IS_NULLABLE"));
            assertEquals(64L, column(env, "gw_virtual_key", "project_code").getLong("CHARACTER_MAXIMUM_LENGTH"));
            assertEquals("NO", column(env, "gw_virtual_key", "allow_project_override").getString("IS_NULLABLE"));
            assertEquals("NO", column(env, "gw_usage_log", "project_code").getString("IS_NULLABLE"));
            assertEquals("NO", column(env, "gw_media_job", "project_code").getString("IS_NULLABLE"));
            for (String field : List.of("allowed_route_types_json", "allowed_cidrs_json")) {
                assertEquals("NO", column(env, "gw_virtual_key", field).getString("IS_NULLABLE"), field);
                assertEquals("[]", env.sqlString("SELECT " + field + " FROM gw_virtual_key WHERE name='V009 key'"), field);
            }
            assertEquals("YES", column(env, "gw_virtual_key", "max_concurrent_requests").getString("IS_NULLABLE"));
            assertEquals("YES", column(env, "gw_project", "max_concurrent_requests").getString("IS_NULLABLE"));
            assertEquals("NO", column(env, "gw_usage_log", "trace_id").getString("IS_NULLABLE"));
            assertEquals("NO", column(env, "gw_media_job", "request_id").getString("IS_NULLABLE"));
            assertEquals("NO", column(env, "gw_media_job", "trace_id").getString("IS_NULLABLE"));
        }
    }

    private static void assertModuleBackfill(TestEnvironment env) throws Exception {
        assertEquals("core", env.sqlString("SELECT module_key FROM sys_menu WHERE route_name='Dashboard'"));
        assertEquals("ledger", env.sqlString("SELECT module_key FROM sys_menu WHERE route_name='LedgerCenter'"));
        assertEquals("ledger", env.sqlString("SELECT module_key FROM sys_menu WHERE permission='ledger:account:read'"));
        assertEquals("ai-gateway", env.sqlString("SELECT module_key FROM sys_menu WHERE route_name='AiGateway'"));
        assertEquals("ai-gateway", env.sqlString("""
                SELECT m.module_key FROM sys_menu m JOIN sys_menu parent ON parent.id=m.parent_id
                WHERE m.route_name='GwDashboard' AND m.type='PAGE' AND parent.route_name='AiGateway'
                """));
        assertEquals("0", env.sqlString("""
                SELECT COUNT(*) FROM sys_menu WHERE permission LIKE 'gw:%' AND module_key<>'ai-gateway'
                """));
        assertNotEquals("0", env.sqlString("""
                SELECT COUNT(*) FROM sys_menu m JOIN sys_menu parent ON parent.id=m.parent_id
                JOIN sys_menu root ON root.id=parent.parent_id
                WHERE m.type='BUTTON' AND parent.type='PAGE' AND root.route_name='AiGateway'
                  AND m.module_key='ai-gateway'
                """));
    }

    private static Row column(TestEnvironment env, String table, String name) throws Exception {
        return await(env.setup.preparedQuery("""
                SELECT IS_NULLABLE,CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? AND COLUMN_NAME=?
                """).execute(io.vertx.sqlclient.Tuple.of(table, name))).iterator().next();
    }

    private static List<JsonObject> history(TestEnvironment env) throws Exception {
        var result = new ArrayList<JsonObject>();
        await(env.setup.query("SELECT module,version,description,checksum FROM schema_migrations ORDER BY module, version").execute())
                .forEach(row -> result.add(row.toJson()));
        return result;
    }

    private static List<String> seeds(TestEnvironment env) throws Exception {
        return List.of(
                env.sqlString("SELECT COUNT(*) FROM sys_menu WHERE permission LIKE 'gw:%'"),
                env.sqlString("SELECT COUNT(*) FROM sys_menu WHERE route_name='AiGateway' OR path LIKE '/gw/%'"),
                env.sqlString("SELECT COUNT(*) FROM sys_role_menu rm JOIN sys_menu m ON m.id=rm.menu_id WHERE m.permission LIKE 'gw:%'"),
                env.sqlString("SELECT COUNT(*) FROM gw_dept_quota_policy WHERE dept_id=0"),
                env.sqlString("SELECT self_key_max_rpm FROM gw_dept_quota_policy WHERE dept_id=0"));
    }
}
