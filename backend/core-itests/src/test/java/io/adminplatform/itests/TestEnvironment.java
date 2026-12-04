package io.adminplatform.itests;

import io.adminplatform.app.Main;
import io.adminplatform.runtime.AppConfig;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.redis.client.Redis;
import io.vertx.sqlclient.Pool;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

final class TestEnvironment implements AutoCloseable {
    private final io.adminplatform.testkit.TestEnvironment delegate;
    final String suffix;
    final String db;
    final String user;
    final String password;
    final String seedPassword;
    final String prefix;
    final String host;
    final int mysqlPort;
    final String redisUrl;
    final Vertx vertx;
    final Redis redis;
    final int port;
    final Path artifacts;
    final Pool setup;
    Main.Running application;

    TestEnvironment(Path artifacts) throws Exception {
        this.delegate = new io.adminplatform.testkit.TestEnvironment(artifacts);
        this.suffix = delegate.suffix;
        this.db = delegate.db;
        this.user = delegate.user;
        this.password = delegate.password;
        this.seedPassword = delegate.seedPassword;
        this.prefix = delegate.prefix;
        this.host = delegate.host;
        this.mysqlPort = delegate.mysqlPort;
        this.redisUrl = delegate.redisUrl;
        this.vertx = delegate.vertx;
        this.redis = delegate.redis;
        this.port = delegate.port;
        this.artifacts = delegate.artifacts;
        this.setup = delegate.setup;
    }

    static String randomGatewayMasterKey() {
        byte[] key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    static String env(String key, String fallback) {
        return io.adminplatform.testkit.TestEnvironment.env(key, fallback);
    }

    static void requireServices() {
        io.adminplatform.testkit.TestEnvironment.requireServices();
    }

    Pool pool(String user, String password, String schema) {
        return delegate.pool(user, password, schema);
    }

    void provision() throws Exception {
        provisionThrough(4);
        migrate(11, true);
        migrate(12, true);
        migrate(13, true);
        migrate(14, true);
    }

    void provisionGateway() throws Exception {
        delegate.migrateBase();
    }

    void provisionThrough(int lastVersion) throws Exception {
        delegate.migrateBaseUpTo(lastVersion);
    }

    void migrate(int version, boolean register) throws Exception {
        delegate.applyBaseMigration(version, register);
    }

    void migrateBase() throws Exception {
        delegate.migrateBase();
    }

    void migrateModule(String moduleName, Path moduleDir) throws Exception {
        delegate.migrateModule(moduleName, moduleDir);
    }

    AppConfig config(int listenPort, boolean single) {
        return delegate.config(listenPort, single);
    }

    AppConfig config(int listenPort, boolean single, Map<String, String> overrides) {
        return delegate.config(listenPort, single, overrides);
    }

    String sqlVersion() throws Exception {
        return delegate.sqlVersion();
    }

    String sqlString(String statement) throws Exception {
        return delegate.sqlString(statement);
    }

    @Override
    public void close() throws Exception {
        Exception problem = null;
        if (application != null) {
            try { await(application.close(), 45); }
            catch (Exception failure) { problem = failure; }
        }
        try { delegate.close(); }
        catch (Exception failure) {
            if (problem == null) problem = failure;
            else problem.addSuppressed(failure);
        }
        if (problem != null) throw problem;
    }

    static <T> T await(Future<T> future) throws Exception {
        return io.adminplatform.testkit.TestEnvironment.await(future);
    }

    static <T> T await(Future<T> future, int timeoutSeconds) throws Exception {
        return io.adminplatform.testkit.TestEnvironment.await(future, timeoutSeconds);
    }
}
