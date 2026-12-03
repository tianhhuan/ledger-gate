package io.adminplatform.persistence;

import io.adminplatform.runtime.AppConfig;
import io.vertx.core.Vertx;
import io.vertx.core.net.ClientSSLOptions;
import io.vertx.mysqlclient.MySQLBuilder;
import io.vertx.mysqlclient.MySQLConnectOptions;
import io.vertx.mysqlclient.SslMode;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import org.slf4j.LoggerFactory;

public final class MySqlPools {
    private MySqlPools() {}

    public static Pool create(Vertx vertx, AppConfig.Database config) {
        var sslMode = SslMode.of(config.sslMode());
        var options = new MySQLConnectOptions().setHost(config.host()).setPort(config.port())
                .setDatabase(config.database()).setUser(config.user()).setPassword(config.password())
                .setSslMode(sslMode).setCharset("utf8mb4").setCachePreparedStatements(true);
        if (sslMode == SslMode.REQUIRED) {
            options.setSslOptions(new ClientSSLOptions().setTrustAll(true));
        }
        return MySQLBuilder.pool().using(vertx).connectingTo(options)
                .with(new PoolOptions().setMaxSize(config.poolSize()).setMaxWaitQueueSize(256))
                .withConnectHandler(connection -> connection.query("SET time_zone = '+00:00'").execute().onComplete(result -> {
                    if (result.failed()) LoggerFactory.getLogger(MySqlPools.class).error("Could not set the MySQL session time zone", result.cause());
                    connection.close();
                })).build();
    }
}
