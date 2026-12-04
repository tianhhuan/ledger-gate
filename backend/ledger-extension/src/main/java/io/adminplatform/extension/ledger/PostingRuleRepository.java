package io.adminplatform.extension.ledger;

import io.adminplatform.api.ApiException;
import io.ledger.core.model.Direction;
import io.ledger.core.model.TxType;
import io.vertx.core.Future;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.mysqlclient.MySQLException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.math.BigInteger;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.adminplatform.extension.ledger.PostingRuleEngine.*;

final class PostingRuleRepository {
    record Definition(String name, String assetCode, TxType txType, String description, boolean enabled, List<Leg> legs) {}
    record Rule(Row header, List<Leg> legs) {
        long id() { return header.getLong("id"); }
        int version() { return header.getInteger("version"); }
        boolean enabled() { return header.getBoolean("enabled"); }
        String ledgerCode() { return header.getString("ledger_code"); }
        String code() { return header.getString("rule_code"); }
        String assetCode() { return header.getString("asset_code"); }
        TxType txType() { return TxType.valueOf(header.getString("tx_type")); }
    }
    record RulePage(List<Rule> items, long total) {}
    record Account(long id, String code, String name, String assetCode) {}

    private final Pool pool;

    PostingRuleRepository(Pool pool) {
        this.pool = pool;
    }

    Future<Rule> create(String ledger, String code, Definition input, String actor) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        return pool.withTransaction(conn -> query(conn, """
                INSERT INTO ledger_posting_rule (ledger_code, rule_code, name, asset_code, tx_type, description,
                    enabled, created_by, updated_by, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, ledger, code, input.name(), input.assetCode(), input.txType().name(), input.description(),
                input.enabled(), actor, actor, now, now)
                .compose(result -> {
                    long id = result.property(MySQLClient.LAST_INSERTED_ID);
                    return replaceLegs(conn, id, input.legs()).compose(ignored -> get(conn, id));
                })).recover(PostingRuleRepository::writeFailure);
    }

    Future<Rule> update(long id, Definition input, String actor) {
        return pool.withTransaction(conn -> query(conn, """
                UPDATE ledger_posting_rule SET name = ?, asset_code = ?, tx_type = ?, description = ?, enabled = ?,
                    version = version + 1, updated_by = ?, updated_at = ? WHERE id = ?
                """, input.name(), input.assetCode(), input.txType().name(), input.description(),
                input.enabled(), actor, LocalDateTime.now(ZoneOffset.UTC), id)
                .compose(result -> {
                    if (result.rowCount() == 0) throw ApiException.missing();
                    return query(conn, "DELETE FROM ledger_posting_rule_leg WHERE rule_id = ?", id);
                })
                .compose(ignored -> replaceLegs(conn, id, input.legs()))
                .compose(ignored -> get(conn, id))).recover(PostingRuleRepository::writeFailure);
    }

    Future<Rule> setEnabled(long id, boolean enabled, String actor) {
        return pool.withTransaction(conn -> query(conn, """
                UPDATE ledger_posting_rule SET enabled = ?, updated_by = ?, updated_at = ? WHERE id = ?
                """, enabled, actor, LocalDateTime.now(ZoneOffset.UTC), id).compose(ignored -> get(conn, id)));
    }

    Future<Rule> get(long id) {
        return pool.withTransaction(conn -> get(conn, id));
    }

    Future<Rule> get(String ledger, String code) {
        return pool.withTransaction(conn -> get(conn, "ledger_code = ? AND rule_code = ?", ledger, code));
    }

    Future<RulePage> list(String ledger, Boolean enabled, String keyword, long page, int size) {
        var conditions = new ArrayList<String>();
        var values = new ArrayList<>();
        if (ledger != null) {
            conditions.add("ledger_code = ?");
            values.add(ledger);
        }
        if (enabled != null) {
            conditions.add("enabled = ?");
            values.add(enabled);
        }
        if (keyword != null && !keyword.isEmpty()) {
            conditions.add("(rule_code LIKE ? ESCAPE '!' OR name LIKE ? ESCAPE '!')");
            String term = "%" + keyword.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            values.add(term);
            values.add(term);
        }
        String where = conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
        Object[] filter = values.toArray();
        return pool.withTransaction(conn -> query(conn, "SELECT COUNT(*) FROM ledger_posting_rule" + where, filter)
                .compose(count -> {
                    long total = count.iterator().next().getLong(0);
                    if (page - 1 > Long.MAX_VALUE / size || (page - 1) * size >= total)
                        return Future.succeededFuture(new RulePage(List.of(), total));
                    values.add(size);
                    values.add((page - 1) * size);
                    return query(conn, "SELECT * FROM ledger_posting_rule" + where + " ORDER BY id DESC LIMIT ? OFFSET ?", values.toArray())
                            .compose(rows -> loadLegs(conn, rows))
                            .map(items -> new RulePage(items, total));
                }));
    }

    Future<Map<String, Account>> accounts(String ledger, Collection<String> codes) {
        var params = Tuple.tuple().addString(ledger);
        codes.forEach(params::addString);
        return pool.preparedQuery("""
                SELECT id, account_code, name, asset_code FROM ledger_account
                WHERE ledger_code = ? AND account_code IN (%s)
                """.formatted(marks(codes.size()))).execute(params).map(rows -> {
            var accounts = new HashMap<String, Account>();
            for (Row row : rows) {
                String code = row.getString("account_code");
                accounts.put(code, new Account(row.getLong("id"), code, row.getString("name"), row.getString("asset_code")));
            }
            return accounts;
        });
    }

    private static Future<Rule> get(SqlClient conn, long id) {
        return get(conn, "id = ?", id);
    }

    private static Future<Rule> get(SqlClient conn, String condition, Object... args) {
        return query(conn, "SELECT * FROM ledger_posting_rule WHERE " + condition, args).compose(rows -> {
            if (rows.size() == 0) throw ApiException.missing();
            return loadLegs(conn, rows).map(List::getFirst);
        });
    }

    private static Future<List<Rule>> loadLegs(SqlClient conn, RowSet<Row> headers) {
        if (headers.size() == 0) return Future.succeededFuture(List.of());
        var ids = Tuple.tuple();
        headers.forEach(row -> ids.addLong(row.getLong("id")));
        return conn.preparedQuery("""
                SELECT * FROM ledger_posting_rule_leg WHERE rule_id IN (%s) ORDER BY rule_id, leg_order
                """.formatted(marks(headers.size()))).execute(ids).map(rows -> {
            var legs = new HashMap<Long, List<Leg>>();
            for (Row row : rows) {
                legs.computeIfAbsent(row.getLong("rule_id"), ignored -> new ArrayList<>()).add(new Leg(
                        row.getInteger("leg_order"), Direction.valueOf(row.getString("direction")),
                        Resolver.valueOf(row.getString("account_resolver")), row.getString("account_ref"),
                        Mode.valueOf(row.getString("calc_mode")), integer(row.getLong("ratio_numerator")),
                        integer(row.getLong("ratio_denominator")), row.getString("memo_template")));
            }
            var rules = new ArrayList<Rule>(headers.size());
            headers.forEach(row -> rules.add(new Rule(row, List.copyOf(legs.get(row.getLong("id"))))));
            return rules;
        });
    }

    private static Future<RowSet<Row>> replaceLegs(SqlClient conn, long id, List<Leg> legs) {
        var batch = legs.stream().map(leg -> Tuple.of(id, leg.order(), leg.direction().name(), leg.resolver().name(),
                leg.accountRef(), leg.mode().name(), stored(leg.numerator()), stored(leg.denominator()), leg.memoTemplate())).toList();
        return conn.preparedQuery("""
                INSERT INTO ledger_posting_rule_leg (rule_id, leg_order, direction, account_resolver, account_ref,
                    calc_mode, ratio_numerator, ratio_denominator, memo_template) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).executeBatch(batch);
    }

    private static BigInteger integer(Long value) {
        return value == null ? null : BigInteger.valueOf(value);
    }

    private static Long stored(BigInteger value) {
        return value == null ? null : value.longValueExact();
    }

    private static String marks(int size) {
        return String.join(",", Collections.nCopies(size, "?"));
    }

    private static Future<RowSet<Row>> query(SqlClient client, String sql, Object... args) {
        return client.preparedQuery(sql).execute(Tuple.wrap(args));
    }

    private static Future<Rule> writeFailure(Throwable cause) {
        if (cause instanceof MySQLException error && error.getErrorCode() == 1062)
            return Future.failedFuture(ApiException.conflict("Posting rule code already exists in this ledger"));
        return Future.failedFuture(cause);
    }
}
