package io.adminplatform.persistence;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class ClasspathMigrationCatalogTest {
    @Test
    void listsOrderedV001ThroughV014MatchingRepositoryFiles(@TempDir Path exportDir) throws Exception {
        List<String> migrations = ClasspathMigrationCatalog.listBaseMigrations();
        assertEquals(14, migrations.size());
        assertTrue(migrations.getFirst().startsWith("V001__"));
        assertTrue(migrations.getLast().startsWith("V014__"));

        Path repoMigrationsDir = locateRepoRoot().resolve("db/migrations");
        List<String> repoFiles;
        try (var stream = Files.list(repoMigrationsDir)) {
            repoFiles = stream
                    .filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.matches("V[0-9]{3}__.*\\.sql"))
                    .sorted()
                    .toList();
        }
        assertEquals(repoFiles, migrations);

        for (String filename : migrations) {
            byte[] repoBytes = Files.readAllBytes(repoMigrationsDir.resolve(filename));
            byte[] classpathBytes = ClasspathMigrationCatalog.readBaseMigrationBytes(filename);
            assertEquals(sha256Hex(repoBytes), sha256Hex(classpathBytes), "SHA-256 mismatch for " + filename);
            assertEquals(new String(repoBytes, StandardCharsets.UTF_8), ClasspathMigrationCatalog.readBaseMigration(filename));
        }

        List<Path> exported = ClasspathMigrationCatalog.exportBaseMigrations(exportDir);
        assertEquals(14, exported.size());
        for (String filename : migrations) {
            Path targetFile = exportDir.resolve(filename);
            assertTrue(Files.isRegularFile(targetFile));
            assertEquals(
                    sha256Hex(Files.readAllBytes(repoMigrationsDir.resolve(filename))),
                    sha256Hex(Files.readAllBytes(targetFile)));
        }
    }

    @Test
    void rejectsInvalidOrMissingMigrationFilenames() {
        assertThrows(IllegalArgumentException.class, () -> ClasspathMigrationCatalog.readBaseMigration("../V001__init_core.sql"));
        assertThrows(IllegalArgumentException.class, () -> ClasspathMigrationCatalog.readBaseMigration("index.txt"));
        assertThrows(IllegalStateException.class, () -> ClasspathMigrationCatalog.readBaseMigration("V999__does_not_exist.sql"));
    }

    private static Path locateRepoRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null && !Files.isDirectory(current.resolve("db/migrations"))) {
            current = current.getParent();
        }
        assertNotNull(current, "Could not locate repository root");
        return current;
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
