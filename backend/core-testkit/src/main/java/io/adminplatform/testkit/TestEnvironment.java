package io.adminplatform.testkit;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.bootstrap.PlatformApplication;
import io.adminplatform.persistence.ClasspathMigrationCatalog;
import io.adminplatform.runtime.AppConfig;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.mysqlclient.MySQLBuilder;
import io.vertx.mysqlclient.MySQLConnectOptions;
import io.vertx.mysqlclient.SslMode;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.mindrot.jbcrypt.BCrypt;

/**
 * Reusable isolated MySQL + Redis test harness for LedgerGate and downstream extension repositories.
 */
public final class TestEnvironment implements AutoCloseable {
    private static final int DDL_TIMEOUT_SECONDS = 45;
    private static final Pattern MODULE_NAME_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,31}$");
    private static final Pattern MIGRATION_FILE_PATTERN = Pattern.compile("^(V[0-9]{3})__([a-zA-Z0-9_]+)\\.sql$");

    public final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 14);
    public final String db = "tmp_verify_" + suffix;
    public final String user = "tmp_user_" + suffix;
    public final String password = UUID.randomUUID().toString();
    public final String seedPassword = UUID.randomUUID().toString();
    public final String prefix = env("REDIS_KEY_PREFIX", "admin-platform-it:") + suffix + ":";
    public final String host = env("IT_MYSQL_HOST", "127.0.0.1");
    public final int mysqlPort = Integer.parseInt(env("IT_MYSQL_PORT", "3306"));
    public final String redisUrl = System.getenv("IT_REDIS_URL");
    public final Vertx vertx = Vertx.vertx(new VertxOptions().setEventLoopPoolSize(2));
    public final Redis redis = Redis.createClient(vertx, redisUrl);
    public final int port;
    public final Path artifacts;
    public final Pool setup;
    public PlatformApplication.Running application;
    private boolean databaseProvisioned;

    public TestEnvironment(Path artifacts) throws Exception {
        this.artifacts = Objects.requireNonNull(artifacts, "artifacts");
        try (var socket = new ServerSocket(0)) {
            this.port = socket.getLocalPort();
        }
        this.setup = pool(user, password, db);
    }

    public static String env(String key, String fallback) {
        return System.getenv().getOrDefault(key, fallback);
    }

    public static void requireServices() {
        boolean configured = !env("IT_MYSQL_ADMIN_PASSWORD", "").isBlank() && !env("IT_REDIS_URL", "").isBlank();
        String message = "Set IT_MYSQL_ADMIN_PASSWORD and IT_REDIS_URL to run the isolated MySQL and Redis tests";
        if (Boolean.getBoolean("it.requireRealServices") && !configured) {
            throw new IllegalStateException(message);
        }
        Assumptions.assumeTrue(configured, message);
    }

    public Pool pool(String user, String password, String schema) {
        var options = new MySQLConnectOptions()
                .setHost(host)
                .setPort(mysqlPort)
                .setUser(user)
                .setPassword(password)
                .setDatabase(schema)
                .setSslMode(SslMode.DISABLED)
                .setCharset("utf8mb4");
        return MySQLBuilder.pool()
                .using(vertx)
                .connectingTo(options)
                .with(new PoolOptions().setMaxSize(1))
                .build();
    }

    private Pool adminPool() {
        return pool(env("IT_MYSQL_ADMIN_USER", "root"), System.getenv("IT_MYSQL_ADMIN_PASSWORD"), "information_schema");
    }

    public synchronized void ensureDatabase() throws Exception {
        if (databaseProvisioned) return;
        Pool admin = adminPool();
        try {
            await(admin.query("CREATE DATABASE " + db + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci").execute(), DDL_TIMEOUT_SECONDS);
            await(admin.query("CREATE USER '" + user + "'@'%' IDENTIFIED BY '" + password + "'").execute(), DDL_TIMEOUT_SECONDS);
            await(admin.query("GRANT ALL PRIVILEGES ON " + db + ".* TO '" + user + "'@'%'").execute(), DDL_TIMEOUT_SECONDS);
            databaseProvisioned = true;
        } finally {
            await(admin.close());
        }
    }

    public void migrateBase() throws Exception {
        migrateBaseUpTo(Integer.MAX_VALUE);
    }

    public void migrateBaseUpTo(int maxVersion) throws Exception {
        ensureDatabase();
        Set<String> applied = appliedVersions("legacy");
        for (String filename : ClasspathMigrationCatalog.listBaseMigrations()) {
            int version = ClasspathMigrationCatalog.parseVersion(filename);
            if (version > maxVersion) continue;
            String versionTag = filename.substring(0, 4);
            if (applied.contains(versionTag)) continue;
            applyBaseMigration(version, true);
        }
    }

    public void applyBaseMigration(int version, boolean register) throws Exception {
        ensureDatabase();
        String prefixVersion = String.format("V%03d__", version);
        String filename = ClasspathMigrationCatalog.listBaseMigrations().stream()
                .filter(name -> name.startsWith(prefixVersion))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown base migration version: V" + String.format("%03d", version)));
        byte[] rawBytes = ClasspathMigrationCatalog.readBaseMigrationBytes(filename);
        String sql = new String(rawBytes, StandardCharsets.UTF_8);
        String checksum = sha256Hex(rawBytes);
        String versionTag = filename.substring(0, 4);
        String description = filename.substring(6, filename.length() - 4).replace('_', ' ');

        await(setup.withConnection(connection -> {
            Future<Void> pending = Future.succeededFuture();
            if (version == 2) {
                String hash = BCrypt.hashpw(seedPassword, BCrypt.gensalt(4));
                pending = connection.preparedQuery("SET @bootstrap_admin_password_hash = ?")
                        .execute(Tuple.of(hash)).mapEmpty();
            }
            String statements = sql.replaceAll("(?m)^\\s*--[^\\r\\n]*", "");
            for (String statement : statements.split(";")) {
                if (!statement.isBlank()) {
                    pending = pending.compose(ignored -> connection.query(statement).execute().mapEmpty());
                }
            }
            if (!register) return pending;
            return pending.compose(ignored -> insertMigrationRecord(connection, "legacy", versionTag, description, checksum));
        }), DDL_TIMEOUT_SECONDS);
    }

    public void migrateModule(String moduleName, Path moduleDir) throws Exception {
        Objects.requireNonNull(moduleName, "moduleName");
        Objects.requireNonNull(moduleDir, "moduleDir");
        if (!MODULE_NAME_PATTERN.matcher(moduleName).matches()) {
            throw new IllegalArgumentException("Invalid migration module name: " + moduleName);
        }
        if ("legacy".equals(moduleName)) {
            throw new IllegalArgumentException("Module name 'legacy' is reserved for base migrations");
        }
        ensureDatabase();

        Path effectiveDir = resolveModuleDir(moduleName, moduleDir);
        if (!Files.isDirectory(effectiveDir)) {
            throw new IllegalArgumentException("Migration directory not found for module " + moduleName + ": " + effectiveDir);
        }

        List<Path> migrationFiles;
        try (var stream = Files.list(effectiveDir)) {
            migrationFiles = stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".sql"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        }
        if (migrationFiles.isEmpty()) {
            throw new IllegalArgumentException("No versioned SQL migrations found for module " + moduleName + " in " + effectiveDir);
        }

        record ModuleMigration(String version, String description, String checksum, String sql) {}
        var planned = new ArrayList<ModuleMigration>();
        var seenVersions = new HashSet<String>();
        for (Path file : migrationFiles) {
            String filename = file.getFileName().toString();
            Matcher matcher = MIGRATION_FILE_PATTERN.matcher(filename);
            if (!matcher.matches()) {
                throw new IllegalArgumentException("Invalid migration filename in module " + moduleName + ": " + filename);
            }
            String version = matcher.group(1);
            String description = matcher.group(2);
            if (description.length() > 255) {
                throw new IllegalArgumentException("Migration description is too long in module " + moduleName + ": " + filename);
            }
            if (!seenVersions.add(version)) {
                throw new IllegalStateException("Duplicate migration version in module " + moduleName + ": " + version);
            }
            byte[] bytes = Files.readAllBytes(file);
            planned.add(new ModuleMigration(version, description.replace('_', ' '), sha256Hex(bytes),
                    new String(bytes, StandardCharsets.UTF_8)));
        }

        boolean hasModuleCol = await(setup.withConnection(this::hasModuleColumn));
        if (!hasModuleCol) {
            throw new IllegalStateException("schema_migrations.module column is missing; apply base migrations through V012 first");
        }

        Map<String, String> existingChecksums = appliedModuleChecksums(moduleName);
        for (ModuleMigration migration : planned) {
            String existing = existingChecksums.get(migration.version());
            if (existing != null && !existing.equals(migration.checksum())) {
                throw new IllegalStateException("Checksum mismatch for " + moduleName + ":" + migration.version());
            }
        }

        for (ModuleMigration migration : planned) {
            if (existingChecksums.containsKey(migration.version())) continue;
            await(setup.withConnection(connection -> {
                Future<Void> pending = Future.succeededFuture();
                String statements = migration.sql().replaceAll("(?m)^\\s*--[^\\r\\n]*", "");
                for (String statement : statements.split(";")) {
                    if (!statement.isBlank()) {
                        pending = pending.compose(ignored -> connection.query(statement).execute().mapEmpty());
                    }
                }
                return pending.compose(ignored -> connection.preparedQuery(
                                "INSERT INTO schema_migrations (module, version, description, checksum) VALUES (?, ?, ?, ?)")
                        .execute(Tuple.of(moduleName, migration.version(), migration.description(), migration.checksum()))
                        .mapEmpty());
            }), DDL_TIMEOUT_SECONDS);
        }
    }

    private static Path resolveModuleDir(String moduleName, Path moduleDir) {
        Path fileName = moduleDir.getFileName();
        if (fileName != null && fileName.toString().equals(moduleName)) {
            return moduleDir;
        }
        Path nested = moduleDir.resolve(moduleName);
        if (Files.isDirectory(nested)) {
            return nested;
        }
        return moduleDir;
    }

    private Set<String> appliedVersions(String moduleName) throws Exception {
        return await(setup.withConnection(connection ->
                hasSchemaMigrationsTable(connection).compose(exists -> {
                    if (!exists) return Future.succeededFuture(Set.<String>of());
                    return hasModuleColumn(connection).compose(hasMod -> {
                        if (hasMod) {
                            return connection.preparedQuery("SELECT version FROM schema_migrations WHERE module = ?")
                                    .execute(Tuple.of(moduleName))
                                    .map(rows -> {
                                        var set = new HashSet<String>();
                                        rows.forEach(row -> set.add(row.getString("version")));
                                        return Set.copyOf(set);
                                    });
                        }
                        if (!"legacy".equals(moduleName)) {
                            return Future.succeededFuture(Set.of());
                        }
                        return connection.query("SELECT version FROM schema_migrations")
                                .execute()
                                .map(rows -> {
                                    var set = new HashSet<String>();
                                    rows.forEach(row -> set.add(row.getString("version")));
                                    return Set.copyOf(set);
                                });
                    });
                })));
    }

    private Map<String, String> appliedModuleChecksums(String moduleName) throws Exception {
        return await(setup.preparedQuery("SELECT version, checksum FROM schema_migrations WHERE module = ?")
                .execute(Tuple.of(moduleName))
                .map(rows -> {
                    var map = new HashMap<String, String>();
                    for (Row row : rows) {
                        map.put(row.getString("version"), row.getString("checksum"));
                    }
                    return Map.copyOf(map);
                }));
    }

    private Future<Void> insertMigrationRecord(SqlConnection connection, String module, String version,
                                               String description, String checksum) {
        return hasModuleColumn(connection).compose(hasMod -> {
            if (hasMod) {
                return connection.preparedQuery(
                                "INSERT INTO schema_migrations (module, version, description, checksum) VALUES (?, ?, ?, ?)")
                        .execute(Tuple.of(module, version, description, checksum)).mapEmpty();
            }
            return connection.preparedQuery(
                            "INSERT INTO schema_migrations (version, description, checksum) VALUES (?, ?, ?)")
                    .execute(Tuple.of(version, description, checksum)).mapEmpty();
        });
    }

    private Future<Boolean> hasSchemaMigrationsTable(SqlConnection connection) {
        return connection.preparedQuery("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = ? AND table_name = 'schema_migrations' AND table_type = 'BASE TABLE'
                """).execute(Tuple.of(db))
                .map(rows -> rows.iterator().next().getLong(0) > 0);
    }

    private Future<Boolean> hasModuleColumn(SqlConnection connection) {
        return connection.preparedQuery("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = ? AND table_name = 'schema_migrations' AND column_name = 'module'
                """).execute(Tuple.of(db))
                .map(rows -> rows.iterator().next().getLong(0) > 0);
    }

    public AppConfig config(int listenPort, boolean single) {
        return config(listenPort, single, Map.of());
    }

    public AppConfig config(int listenPort, boolean single, Map<String, String> overrides) {
        Map<String, String> values = new HashMap<>();
        values.put("HTTP_HOST", "127.0.0.1");
        values.put("HTTP_PORT", Integer.toString(listenPort));
        values.put("HTTP_INSTANCES", "2");
        values.put("HTTP_TIMEOUT_MS", "10000");
        values.put("EVENT_CAPACITY", "1");
        values.put("AVATAR_DIR", artifacts.resolve("avatars").toString());
        values.put("MYSQL_HOST", host);
        values.put("MYSQL_PORT", Integer.toString(mysqlPort));
        values.put("MYSQL_DATABASE", db);
        values.put("MYSQL_POOL_SIZE", "1");
        values.put("MYSQL_SSL_MODE", "DISABLED");
        values.put("MYSQL_USER", user);
        values.put("MYSQL_PASSWORD", password);
        values.put("REDIS_URL", redisUrl);
        values.put("REDIS_KEY_PREFIX", prefix);
        values.put("APP_JWT_SECRET", suffix + suffix + suffix);
        values.put("AUTH_BCRYPT_COST", "4");
        values.put("AUTH_SINGLE_SESSION", Boolean.toString(single));
        values.putAll(overrides);
        values.put("MYSQL_POOL_SIZE", env("MYSQL_POOL_SIZE", values.get("MYSQL_POOL_SIZE")));
        return AppConfig.from(values);
    }

    public Future<PlatformApplication.Running> start(AppConfig config) {
        return PlatformApplication.start(config).andThen(result -> {
            if (result.succeeded()) this.application = result.result();
        });
    }

    public Future<PlatformApplication.Running> start(AppConfig config, List<AdminExtension> extensions) {
        return PlatformApplication.start(config, extensions).andThen(result -> {
            if (result.succeeded()) this.application = result.result();
        });
    }

    public String sqlVersion() throws Exception {
        Pool admin = adminPool();
        try {
            return await(admin.query("SELECT VERSION()").execute()).iterator().next().getString(0);
        } finally {
            await(admin.close());
        }
    }

    public String sqlString(String statement) throws Exception {
        return await(setup.query(statement).execute()).iterator().next().getValue(0).toString();
    }

    @Override
    public void close() throws Exception {
        Exception problem = null;
        if (application != null) {
            try { await(application.close(), DDL_TIMEOUT_SECONDS); }
            catch (Exception failure) { problem = failure; }
        }
        try { await(setup.close()); }
        catch (Exception failure) { if (problem == null) problem = failure; else problem.addSuppressed(failure); }
        Pool admin = adminPool();
        try { await(admin.query("DROP DATABASE IF EXISTS " + db).execute(), DDL_TIMEOUT_SECONDS); }
        catch (Exception failure) { if (problem == null) problem = failure; else problem.addSuppressed(failure); }
        try { await(admin.query("DROP USER IF EXISTS '" + user + "'@'%'").execute(), DDL_TIMEOUT_SECONDS); }
        catch (Exception failure) { if (problem == null) problem = failure; else problem.addSuppressed(failure); }
        try {
            var residual = await(admin.preparedQuery("""
                    SELECT (SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name = ?)
                         + (SELECT COUNT(*) FROM mysql.user WHERE user = ?)
                    """).execute(Tuple.of(db, user)));
            if (residual.iterator().next().getLong(0) != 0)
                throw new IllegalStateException("Test MySQL database or user still exists");
        } catch (Exception failure) { if (problem == null) problem = failure; else problem.addSuppressed(failure); }
        try { await(admin.close()); }
        catch (Exception failure) { if (problem == null) problem = failure; else problem.addSuppressed(failure); }
        try {
            for (String key : redisKeys()) await(redis.send(Request.cmd(Command.DEL).arg(key)));
            if (!redisKeys().isEmpty()) throw new IllegalStateException("Test Redis prefix still contains keys");
        } catch (Exception failure) { if (problem == null) problem = failure; else problem.addSuppressed(failure); }
        try { await(redis.close()); }
        catch (Exception failure) { if (problem == null) problem = failure; else problem.addSuppressed(failure); }
        try { await(vertx.close()); }
        catch (Exception failure) { if (problem == null) problem = failure; else problem.addSuppressed(failure); }
        if (problem != null) throw problem;
    }

    private List<String> redisKeys() throws Exception {
        var keys = new ArrayList<String>();
        String cursor = "0";
        do {
            var batch = await(redis.send(Request.cmd(Command.SCAN).arg(cursor).arg("MATCH").arg(prefix + "*").arg("COUNT").arg(200)));
            cursor = batch.get(0).toString();
            batch.get(1).forEach(key -> keys.add(key.toString()));
        } while (!cursor.equals("0"));
        return keys;
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    public static <T> T await(Future<T> future) throws Exception {
        return await(future, 15);
    }

    public static <T> T await(Future<T> future, int timeoutSeconds) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(timeoutSeconds, TimeUnit.SECONDS);
    }
}
