package io.adminplatform.extension.gateway;

import io.adminplatform.api.ApiException;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import java.time.Instant;
import java.time.format.DateTimeFormatterBuilder;

import static io.adminplatform.extension.gateway.GwHttpSupport.*;

final class GwProviderKeys {
    private static final java.time.format.DateTimeFormatter UTC_MILLIS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    private final Pool pool;
    private final GwProviders providers;
    private final GwCryptoService crypto;
    private final GwEpochService epochs;
    private final GwKeyCooldownTracker cooldowns;
    private final Vertx vertx;

    GwProviderKeys(Pool pool, GwProviders providers, GwCryptoService crypto, GwEpochService epochs,
                   GwKeyCooldownTracker cooldowns, Vertx vertx) {
        this.pool = pool;
        this.providers = providers;
        this.crypto = crypto;
        this.epochs = epochs;
        this.cooldowns = cooldowns;
        this.vertx = vertx;
    }

    Future<JsonArray> list(RoutingContext ctx) {
        long providerId = providerId(ctx);
        return pool.withTransaction(conn -> GwProviders.provider(conn, providerId, false)
                .compose(ignored -> sql(conn, "SELECT * FROM gw_provider_key WHERE provider_id=? ORDER BY priority,id", providerId))
                .map(rows -> {
                    var keys = new JsonArray();
                    for (Row row : rows) keys.add(view(row));
                    return keys;
                }));
    }

    Future<JsonObject> create(RoutingContext ctx) {
        long providerId = providerId(ctx);
        var input = body(ctx);
        String plaintext = input.getString("apiKey");
        if (plaintext.isBlank()) throw ApiException.invalid("apiKey", "Credential is required");
        GwProviders.validateCredential(plaintext);
        var credential = crypto.encrypt(plaintext);
        return pool.withTransaction(conn -> GwProviders.provider(conn, providerId, true)
                .compose(ignored -> insert(conn, providerId, input.getString("label"), credential,
                        input.getInteger("weight", 100), input.getInteger("priority", 10),
                        input.getBoolean("enabled", true), input.getString("remark")))
                .compose(result -> key(conn, providerId, result.property(MySQLClient.LAST_INSERTED_ID))))
                .compose(row -> epochs.changed("provider-key:create").map(view(row)));
    }

    Future<JsonObject> update(RoutingContext ctx) {
        long providerId = providerId(ctx);
        long keyId = keyId(ctx);
        var input = body(ctx);
        String plaintext = input.getString("apiKey");
        GwProviders.validateCredential(plaintext);
        var credential = plaintext == null || plaintext.isBlank() ? null : crypto.encrypt(plaintext);
        return pool.withTransaction(conn -> GwProviders.provider(conn, providerId, true)
                .compose(ignored -> key(conn, providerId, keyId))
                .compose(row -> sql(conn, """
                        UPDATE gw_provider_key SET label=?,weight=?,priority=?,enabled=?,remark=?,
                            api_key_ciphertext=?,api_key_iv=?,api_key_key_version=?,api_key_masked=?,
                            updated_at=UTC_TIMESTAMP(3) WHERE id=? AND provider_id=?
                        """, input.getString("label"), input.getInteger("weight"), input.getInteger("priority"),
                        input.getBoolean("enabled"), input.getString("remark"),
                        credential == null ? row.getString("api_key_ciphertext") : credential.ciphertext(),
                        credential == null ? row.getString("api_key_iv") : credential.iv(),
                        credential == null ? row.getInteger("api_key_key_version") : credential.keyVersion(),
                        credential == null ? row.getString("api_key_masked") : "********", keyId, providerId))
                .compose(ignored -> key(conn, providerId, keyId)))
                .compose(row -> {
                    if (credential != null) cooldowns.reset(keyId);
                    return epochs.changed("provider-key:update").map(view(row));
                });
    }

    Future<Void> delete(RoutingContext ctx) {
        long providerId = providerId(ctx);
        long keyId = keyId(ctx);
        return pool.withTransaction(conn -> GwProviders.provider(conn, providerId, true)
                .compose(ignored -> key(conn, providerId, keyId))
                .compose(ignored -> first(conn, "SELECT id FROM gw_provider_key WHERE provider_id=? AND id<>? LIMIT 1", providerId, keyId))
                .compose(other -> {
                    if (other == null) throw ApiException.conflict("Disable the last provider key to keep the pool inactive");
                    return deleted(sql(conn, "DELETE FROM gw_provider_key WHERE id=? AND provider_id=?", keyId, providerId));
                })).compose(ignored -> {
                    cooldowns.reset(keyId);
                    return epochs.changed("provider-key:delete").mapEmpty();
                });
    }

    Future<JsonObject> test(RoutingContext ctx) {
        long providerId = providerId(ctx);
        long keyId = keyId(ctx);
        return requireRow(pool, """
                SELECT p.protocol,p.base_url,p.timeout_ms,p.default_headers_json,k.api_key_ciphertext,k.api_key_iv
                FROM gw_provider_key k JOIN gw_provider p ON p.id=k.provider_id WHERE k.id=? AND p.id=?
                """, keyId, providerId).compose(row ->
                providers.probe(row.getString("protocol"), row.getString("base_url"), row.getInteger("timeout_ms"),
                        row.getJsonObject("default_headers_json"),
                        () -> crypto.decrypt(row.getString("api_key_ciphertext"), row.getString("api_key_iv"))));
    }

    Future<Void> resetCooldown(RoutingContext ctx) {
        long keyId = keyId(ctx);
        return key(pool, providerId(ctx), keyId).compose(ignored ->
                vertx.eventBus().request(GwKeyCooldownTracker.RESET, keyId).mapEmpty());
    }

    static Future<RowSet<Row>> insert(SqlClient db, long providerId, String label, GwCryptoService.Encrypted credential,
                                      int weight, int priority, boolean enabled, String remark) {
        return sql(db, """
                INSERT INTO gw_provider_key (provider_id,label,api_key_ciphertext,api_key_iv,api_key_key_version,
                    api_key_masked,weight,priority,enabled,remark,created_at,updated_at)
                VALUES (?,?,?,?,?,'********',?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, providerId, label, credential.ciphertext(), credential.iv(), credential.keyVersion(),
                weight, priority, enabled, remark);
    }

    static Future<Long> replaceDefault(SqlClient db, long providerId, GwCryptoService.Encrypted credential) {
        return first(db, """
                SELECT id FROM gw_provider_key WHERE provider_id=? ORDER BY (label='Default') DESC,id LIMIT 1
                """, providerId).compose(row -> {
            if (row == null) return Future.succeededFuture(-providerId);
            long id = row.getLong("id");
            return sql(db, """
                    UPDATE gw_provider_key SET api_key_ciphertext=?,api_key_iv=?,api_key_key_version=?,
                        api_key_masked='********',updated_at=UTC_TIMESTAMP(3) WHERE id=? AND provider_id=?
                    """, credential.ciphertext(), credential.iv(), credential.keyVersion(), id, providerId).map(id);
        });
    }

    private static Future<Row> key(SqlClient db, long providerId, long keyId) {
        return requireRow(db, "SELECT * FROM gw_provider_key WHERE provider_id=? AND id=?", providerId, keyId);
    }

    private JsonObject view(Row row) {
        long keyId = row.getLong("id");
        var state = cooldowns.snapshotState(keyId);
        boolean coolingDown = cooldowns.isCoolingDown(state);
        String until = coolingDown ? UTC_MILLIS.format(Instant.ofEpochMilli(state.cooldownUntilEpochMs())) : null;
        return timestamps(row, new JsonObject().put("id", Long.toString(keyId))
                .put("providerId", Long.toString(row.getLong("provider_id"))).put("label", row.getString("label"))
                .put("weight", row.getInteger("weight")).put("priority", row.getInteger("priority"))
                .put("enabled", row.getBoolean("enabled")).put("remark", row.getString("remark"))
                .put("apiKeyMasked", row.getString("api_key_masked")).put("cooldownUntil", until)
                .put("modelCooldownCount", cooldowns.modelCoolingCount(keyId)).put("coolingDown", coolingDown).put("lastErrorCode", state == null ? null : state.lastErrorCode()));
    }

    private static long providerId(RoutingContext ctx) {
        return id(ctx.pathParam("providerId"), "providerId");
    }

    private static long keyId(RoutingContext ctx) {
        return id(ctx.pathParam("keyId"), "keyId");
    }
}
