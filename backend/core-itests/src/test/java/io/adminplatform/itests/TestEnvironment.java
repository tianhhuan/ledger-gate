package io.adminplatform.itests;

import io.adminplatform.app.Main;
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
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.mindrot.jbcrypt.BCrypt;

final class TestEnvironment implements AutoCloseable {
    private static final int DDL_TIMEOUT_SECONDS = 45;
    private static final List<String> MIGRATIONS = List.of(
            "V001__init_core.sql", "V002__seed_core.sql", "V003__ledger_core.sql", "V004__ledger_admin_seed.sql",
            "V005__ai_gateway.sql", "V006__ai_gateway_admin_seed.sql", "V007__ai_gateway_control_plane.sql",
            "V008__ai_gateway_v1_3.sql", "V009__ai_gateway_v1_4_finops.sql", "V010__ai_gateway_v1_5.sql",
            "V011__ledger_v1_6.sql", "V012__platform_extensibility.sql", "V013__outbox_event.sql",
            "V014__outbox_poll_index_fix.sql");

    final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 14);
    final String db = "tmp_verify_" + suffix;
    final String user = "tmp_user_" + suffix;
    final String password = UUID.randomUUID().toString();
    final String seedPassword = UUID.randomUUID().toString();
    final String prefix = env("REDIS_KEY_PREFIX", "admin-platform-it:") + suffix + ":";
    final String host = env("IT_MYSQL_HOST", "127.0.0.1");
    final int mysqlPort = Integer.parseInt(env("IT_MYSQL_PORT", "3306"));
    final String redisUrl = System.getenv("IT_REDIS_URL");
    final Vertx vertx = Vertx.vertx(new VertxOptions().setEventLoopPoolSize(2));
    final Redis redis = Redis.createClient(vertx, redisUrl);
    final int port;
    final Path artifacts;
    final Pool setup;
    Main.Running application;

    TestEnvironment(Path artifacts) throws Exception {
        this.artifacts = artifacts;
        try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        setup = pool(user, password, db);
    }

    static String randomGatewayMasterKey() {
        byte[] key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        return java.util.Base64.getEncoder().encodeToString(key);
    }

    static String env(String key, String fallback) { return System.getenv().getOrDefault(key, fallback); }

    static void requireServices() {
        boolean configured = !env("IT_MYSQL_ADMIN_PASSWORD", "").isBlank() && !env("IT_REDIS_URL", "").isBlank();
        String message = "Set IT_MYSQL_ADMIN_PASSWORD and IT_REDIS_URL to run the isolated MySQL and Redis tests";
        if (Boolean.getBoolean("it.requireRealServices") && !configured) throw new IllegalStateException(message);
        Assumptions.assumeTrue(configured, message);
    }

    Pool pool(String user, String password, String schema) {
        var options = new MySQLConnectOptions().setHost(host).setPort(mysqlPort).setUser(user)
                .setPassword(password).setDatabase(schema).setSslMode(SslMode.DISABLED).setCharset("utf8mb4");
        return MySQLBuilder.pool().using(vertx).connectingTo(options).with(new PoolOptions().setMaxSize(1)).build();
    }

    private Pool adminPool() {
        return pool(env("IT_MYSQL_ADMIN_USER", "root"), System.getenv("IT_MYSQL_ADMIN_PASSWORD"), "information_schema");
    }

    void provision() throws Exception {
        provisionThrough(4);
        migrate(11, true);
    }

    void provisionGateway() throws Exception { provisionThrough(MIGRATIONS.size()); }

    void provisionThrough(int lastVersion) throws Exception {
        Pool admin = adminPool();
        try {
            await(admin.query("CREATE DATABASE " + db + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci").execute(), DDL_TIMEOUT_SECONDS);
            await(admin.query("CREATE USER '" + user + "'@'%' IDENTIFIED BY '" + password + "'").execute(), DDL_TIMEOUT_SECONDS);
            await(admin.query("GRANT ALL PRIVILEGES ON " + db + ".* TO '" + user + "'@'%'").execute(), DDL_TIMEOUT_SECONDS);
        } finally {
            await(admin.close());
        }
        for (int version = 1; version <= lastVersion; version++) migrate(version, true);
    }

    void migrate(int version, boolean register) throws Exception {
        String migration = MIGRATIONS.get(version - 1);
        Path file = ContractTest.root().resolve("db/migrations").resolve(migration);
        String statements = Files.readString(file).replaceAll("(?m)^\\s*--[^\\r\\n]*", "");
        String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        await(setup.withConnection(connection -> {
            Future<Void> pending = Future.succeededFuture();
            if (version == 2) {
                String hash = BCrypt.hashpw(seedPassword, BCrypt.gensalt(4));
                pending = connection.preparedQuery("SET @bootstrap_admin_password_hash = ?")
                        .execute(io.vertx.sqlclient.Tuple.of(hash)).mapEmpty();
            }
            for (String statement : statements.split(";")) if (!statement.isBlank()) {
                pending = pending.compose(ignored -> connection.query(statement).execute().mapEmpty());
            }
            if (!register) return pending;
            return pending.compose(ignored -> connection.preparedQuery(
                            "INSERT INTO schema_migrations (version,description,checksum) VALUES (?,?,?)")
                    .execute(io.vertx.sqlclient.Tuple.of(migration.substring(0, 4),
                            migration.substring(6, migration.length() - 4).replace('_', ' '), checksum)).mapEmpty());
        }), DDL_TIMEOUT_SECONDS);
    }

    AppConfig config(int listenPort, boolean single) {
        return config(listenPort, single, Map.of());
    }

    AppConfig config(int listenPort, boolean single, Map<String, String> overrides) {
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

    String sqlVersion() throws Exception {
        Pool admin = adminPool();
        try {
            return await(admin.query("SELECT VERSION()").execute()).iterator().next().getString(0);
        } finally {
            await(admin.close());
        }
    }

    String sqlString(String statement) throws Exception {
        return await(setup.query(statement).execute()).iterator().next().getValue(0).toString();
    }

    @Override public void close() throws Exception {
        Exception problem = null;
        if (application != null) try { await(application.close(), DDL_TIMEOUT_SECONDS); }
        catch (Exception failure) { problem = failure; }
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
                    """).execute(io.vertx.sqlclient.Tuple.of(db, user)));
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
        var keys = new java.util.ArrayList<String>();
        String cursor = "0";
        do {
            var batch = await(redis.send(Request.cmd(Command.SCAN).arg(cursor).arg("MATCH").arg(prefix + "*").arg("COUNT").arg(200)));
            cursor = batch.get(0).toString();
            batch.get(1).forEach(key -> keys.add(key.toString()));
        } while (!cursor.equals("0"));
        return keys;
    }

    static <T> T await(Future<T> future) throws Exception {
        return await(future, 15);
    }

    static <T> T await(Future<T> future, int timeoutSeconds) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(timeoutSeconds, TimeUnit.SECONDS);
    }
}
