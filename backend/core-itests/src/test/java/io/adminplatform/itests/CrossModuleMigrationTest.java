package io.adminplatform.itests;

import io.adminplatform.persistence.SchemaBaseline;
import io.vertx.sqlclient.Tuple;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

final class CrossModuleMigrationTest {
    @Test
    void replaysBaseAndExternalModuleMigrationsIntoSchemaMigrations(@TempDir Path tempDir) throws Exception {
        TestEnvironment.requireServices();
        Path artifacts = tempDir.resolve("artifacts");
        Path modulesRoot = tempDir.resolve("modules");
        Path demoModuleDir = modulesRoot.resolve("demo-mod");
        Files.createDirectories(artifacts);
        Files.createDirectories(demoModuleDir);

        String moduleSql = """
                CREATE TABLE IF NOT EXISTS demo_mod_item (
                    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
                    name VARCHAR(64) NOT NULL,
                    PRIMARY KEY (id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
                """;
        Path sqlFile = demoModuleDir.resolve("V001__test.sql");
        Files.writeString(sqlFile, moduleSql, StandardCharsets.UTF_8);
        String expectedChecksum = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(sqlFile)));

        try (var env = new TestEnvironment(artifacts)) {
            env.migrateBase();
            await(new SchemaBaseline(env.setup).verify());

            env.migrateModule("demo-mod", modulesRoot);
            assertEquals("14", env.sqlString("SELECT COUNT(*) FROM schema_migrations WHERE module='legacy'"));
            assertEquals("1", env.sqlString("SELECT COUNT(*) FROM schema_migrations WHERE module='demo-mod'"));
            var row = await(env.setup.preparedQuery(
                    "SELECT version, description, checksum FROM schema_migrations WHERE module = ?")
                    .execute(Tuple.of("demo-mod"))).iterator().next();
            assertEquals("V001", row.getString("version"));
            assertEquals("test", row.getString("description"));
            assertEquals(expectedChecksum, row.getString("checksum"));
            assertEquals("1", env.sqlString(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'demo_mod_item'"));

            // Re-running with identical file is idempotent
            env.migrateModule("demo-mod", modulesRoot);

            // Tampering checksum must fail fast
            Files.writeString(sqlFile, moduleSql + "\n-- tampered\n", StandardCharsets.UTF_8);
            assertThrows(IllegalStateException.class, () -> env.migrateModule("demo-mod", modulesRoot));
        }
    }
}
