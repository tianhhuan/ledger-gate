package io.adminplatform.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Read-only catalog of base LedgerGate SQL migrations packaged inside {@code core-persistence}.
 */
public final class ClasspathMigrationCatalog {
    public static final String RESOURCE_PREFIX = "META-INF/ledgergate/migrations/";
    private static final String INDEX_RESOURCE = RESOURCE_PREFIX + "index.txt";
    private static final Pattern FILENAME_PATTERN = Pattern.compile("^(V[0-9]{3})__([a-zA-Z0-9_]+)\\.sql$");

    private ClasspathMigrationCatalog() {}

    public static List<String> listBaseMigrations() {
        String rawIndex = readResourceText(INDEX_RESOURCE);
        var filenames = new ArrayList<String>();
        int previousVersion = 0;
        for (String line : rawIndex.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) continue;
            int version = parseVersion(trimmed);
            if (version <= previousVersion) {
                throw new IllegalStateException("Migration index is out of order at " + trimmed);
            }
            previousVersion = version;
            filenames.add(trimmed);
        }
        if (filenames.isEmpty()) {
            throw new IllegalStateException("Base migration index is empty: " + INDEX_RESOURCE);
        }
        return List.copyOf(filenames);
    }

    public static String readBaseMigration(String filename) {
        return new String(readBaseMigrationBytes(filename), StandardCharsets.UTF_8);
    }

    public static byte[] readBaseMigrationBytes(String filename) {
        validateFilename(filename);
        return readResourceBytes(RESOURCE_PREFIX + filename);
    }

    public static List<Path> exportBaseMigrations(Path targetDir) throws IOException {
        Objects.requireNonNull(targetDir, "targetDir");
        Files.createDirectories(targetDir);
        var exported = new ArrayList<Path>();
        for (String filename : listBaseMigrations()) {
            Path destination = targetDir.resolve(filename);
            Files.write(destination, readBaseMigrationBytes(filename));
            exported.add(destination);
        }
        return List.copyOf(exported);
    }

    public static int parseVersion(String filename) {
        Matcher matcher = validateFilename(filename);
        return Integer.parseInt(matcher.group(1).substring(1));
    }

    private static Matcher validateFilename(String filename) {
        if (filename == null || filename.isBlank()) {
            throw new IllegalArgumentException("Migration filename must not be blank");
        }
        Matcher matcher = FILENAME_PATTERN.matcher(filename);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Invalid base migration filename: " + filename);
        }
        return matcher;
    }

    private static String readResourceText(String resourcePath) {
        return new String(readResourceBytes(resourcePath), StandardCharsets.UTF_8);
    }

    private static byte[] readResourceBytes(String resourcePath) {
        try (InputStream input = openResource(resourcePath)) {
            if (input == null) {
                throw new IllegalStateException("Missing classpath migration resource: " + resourcePath);
            }
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new IllegalStateException("Failed to read classpath migration resource: " + resourcePath, failure);
        }
    }

    private static InputStream openResource(String resourcePath) {
        ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        if (contextLoader != null) {
            InputStream stream = contextLoader.getResourceAsStream(resourcePath);
            if (stream != null) return stream;
        }
        ClassLoader ownLoader = ClasspathMigrationCatalog.class.getClassLoader();
        if (ownLoader != null) {
            InputStream stream = ownLoader.getResourceAsStream(resourcePath);
            if (stream != null) return stream;
        }
        return ClasspathMigrationCatalog.class.getResourceAsStream("/" + resourcePath);
    }
}
