package io.adminplatform.persistence;

import io.adminplatform.api.ApiException;
import io.adminplatform.api.PageQuery;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import java.nio.charset.StandardCharsets;

public final class ConfigRepository {
    private static final String FIELDS = "id,config_key,config_value,value_type,group_name,is_public,description,created_at,updated_at,created_by,updated_by";
    private final Pool pool;

    public ConfigRepository(Pool pool) { this.pool = pool; }

    public Future<String> value(String key) {
        return Sql.required(pool, "SELECT config_value FROM sys_config WHERE config_key=?", key)
                .map(row -> row.getString("config_value"));
    }

    public Future<JsonObject> authenticationSettings() {
        return Sql.query(pool, "SELECT config_key,config_value FROM sys_config WHERE config_key IN "
                + "('auth.captcha.enabled','auth.access.ttl.seconds','auth.session.ttl.seconds')").map(rows -> {
            var result = new JsonObject();
            rows.forEach(row -> result.put(row.getString("config_key"), row.getString("config_value")));
            return result;
        });
    }

    public Future<JsonArray> publicValues() {
        return Sql.query(pool, "SELECT * FROM sys_config WHERE is_public ORDER BY config_key")
                .map(rows -> new JsonArray(Sql.map(rows, row -> Sql.json(row, "config_key,config_value,value_type"))));
    }

    public Future<JsonObject> list(PageQuery page) {
        var filter = new Sql.Filter().eq("group_name", page.filter("groupName")).eq("is_public", page.filter("isPublic"))
                .eq("value_type", page.filter("valueType")).keyword(page.keyword(), "config_key", "group_name", "description");
        return Sql.page(pool, "sys_config", filter, page, "configKey,id", "configKey,groupName,updatedAt,id",
                row -> Sql.json(row, FIELDS));
    }

    public Future<JsonObject> update(String actor, String key, String value) {
        return SqlTransactions.write(pool, conn -> Sql.required(conn, "SELECT * FROM sys_config WHERE config_key=? FOR UPDATE", key)
                .compose(row -> {
                    validate(row.getString("value_type"), value);
                    return Sql.update(conn, "sys_config", Sql.text(row, "id"), new JsonObject()
                            .put("configValue", value).put("updatedBy", actor));
                }).compose(ignored -> Sql.required(conn, "SELECT * FROM sys_config WHERE config_key=?", key))
                .map(row -> Sql.json(row, FIELDS)));
    }

    private static void validate(String type, String value) {
        if (value.getBytes(StandardCharsets.UTF_8).length > 65535)
            throw ApiException.invalid("configValue", "Value exceeds 65535 UTF-8 bytes");
        boolean valid = switch (type) {
            case "BOOL" -> value.equals("true") || value.equals("false");
            case "NUMBER" -> value.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?");
            case "JSON" -> {
                try {
                    // Wrapping allows scalar JSON while forcing the parser to consume the full input.
                    yield new JsonArray("[" + value + "]").size() == 1;
                } catch (RuntimeException ignored) { yield false; }
            }
            default -> true;
        };
        if (!valid) throw ApiException.invalid("configValue", "Value must match " + type);
    }
}
