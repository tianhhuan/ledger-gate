package io.adminplatform.persistence;

import io.adminplatform.api.PageQuery;
import io.adminplatform.api.WriteCommand;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlClient;

public final class DictRepository {
    private static final String DICT = "id,code,name,description,enabled,created_at,updated_at,created_by,updated_by";
    private static final String ITEM = "id,dict_id,label,value,color_tag,sort,enabled,created_at,updated_at,created_by,updated_by";
    private final Pool pool;

    public DictRepository(Pool pool) { this.pool = pool; }

    public Future<JsonObject> lookup(String code) {
        return SqlTransactions.readOnly(pool, conn -> Sql.required(conn, "SELECT * FROM sys_dict WHERE code=? AND enabled", code)
                .compose(dict -> Sql.query(conn, "SELECT * FROM sys_dict_item WHERE dict_id=? AND enabled ORDER BY sort,id",
                                Sql.id(Sql.text(dict, "id")))
                        .map(rows -> Sql.json(dict, "code,name").put("items", new JsonArray(
                                Sql.map(rows, row -> Sql.json(row, "label,value,color_tag,sort")))))));
    }

    public Future<JsonObject> list(PageQuery page) {
        var filter = new Sql.Filter().eq("enabled", page.filter("enabled")).keyword(page.keyword(), "code", "name");
        return Sql.page(pool, "sys_dict", filter, page, "code,id", "code,name,createdAt,id", row -> Sql.json(row, DICT));
    }

    public Future<JsonObject> get(String id) { return dict(pool, id, false); }

    private static Future<JsonObject> dict(SqlClient conn, String id, boolean lock) {
        return Sql.required(conn, "SELECT * FROM sys_dict WHERE id=?" + (lock ? " FOR UPDATE" : ""), Sql.id(id))
                .map(row -> Sql.json(row, DICT));
    }

    public Future<JsonObject> save(String actor, String id, WriteCommand command) {
        return SqlTransactions.write(pool, conn -> {
            var values = command.json().put("updatedBy", actor);
            Future<String> saved = id == null ? Sql.insert(conn, "sys_dict", values.put("createdBy", actor))
                    : dict(conn, id, true).compose(row -> Sql.update(conn, "sys_dict", id, values)).map(id);
            return saved.compose(key -> dict(conn, key, false));
        });
    }

    public Future<Void> delete(String id) {
        return SqlTransactions.write(pool, conn -> dict(conn, id, true)
                .compose(row -> Sql.query(conn, "DELETE FROM sys_dict WHERE id=?", Sql.id(id))).mapEmpty());
    }

    public Future<JsonObject> listItems(String dictId, PageQuery page) {
        var filter = new Sql.Filter().eq("dict_id", Sql.id(dictId)).eq("enabled", page.filter("enabled"))
                .keyword(page.keyword(), "label", "value");
        return SqlTransactions.readOnly(pool, conn -> dict(conn, dictId, false).compose(row -> Sql.page(conn,
                "sys_dict_item", filter, page, "sort,id", "sort,label,value,id", item -> Sql.json(item, ITEM))));
    }

    public Future<JsonObject> getItem(String dictId, String id) { return item(pool, dictId, id, false); }

    private static Future<JsonObject> item(SqlClient conn, String dictId, String id, boolean lock) {
        return Sql.required(conn, "SELECT * FROM sys_dict_item WHERE id=? AND dict_id=?" + (lock ? " FOR UPDATE" : ""),
                Sql.id(id), Sql.id(dictId)).map(row -> Sql.json(row, ITEM));
    }

    public Future<JsonObject> saveItem(String actor, String dictId, String id, WriteCommand command) {
        return SqlTransactions.write(pool, conn -> {
            var values = command.json().put("updatedBy", actor);
            Future<String> saved = id == null ? dict(conn, dictId, true).compose(row -> Sql.insert(conn, "sys_dict_item",
                    values.put("createdBy", actor).put("dictId", dictId)))
                    : item(conn, dictId, id, true).compose(row -> Sql.update(conn, "sys_dict_item", id, values)).map(id);
            return saved.compose(key -> item(conn, dictId, key, false));
        });
    }

    public Future<Void> deleteItem(String dictId, String id) {
        return SqlTransactions.write(pool, conn -> item(conn, dictId, id, true)
                .compose(row -> Sql.query(conn, "DELETE FROM sys_dict_item WHERE id=?", Sql.id(id))).mapEmpty());
    }
}
