package io.adminplatform.extension.ledger;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.sqlclient.Cursor;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import java.math.BigInteger;
import java.time.Instant;
import java.time.ZoneOffset;

import static io.adminplatform.extension.ledger.LedgerPeriodCalculator.Balance;
import static io.adminplatform.extension.ledger.LedgerPeriodRepository.BalanceQuery;

final class LedgerCsv {
    static final String UTF8_BOM = "\uFEFF";
    private static final int BATCH_SIZE = 500;
    private static final String HEADER = row("ledger_code", "source", "period_key", "asset_code", "scale", "account_code",
            "account_name", "account_type", "normal_side", "opening_balance_minor", "period_debit_minor", "period_credit_minor",
            "closing_balance_minor", "opening_balance", "period_debit", "period_credit", "closing_balance");

    private LedgerCsv() {}

    static String row(String... cells) {
        return String.join(",", cells) + "\r\n";
    }

    static String text(String value) {
        if (value == null || value.isEmpty()) return "";
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if ("=+-@\t\r".indexOf(character) >= 0) {
                value = "'" + value;
                break;
            }
            if (!Character.isWhitespace(character) && !Character.isSpaceChar(character)) break;
        }
        if (value.indexOf(',') >= 0 || value.indexOf('"') >= 0 || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0)
            return '"' + value.replace("\"", "\"\"") + '"';
        return value;
    }

    static String display(BigInteger amount, int scale) {
        if (scale == 0) return amount.toString();
        String digits = amount.abs().toString();
        digits = "0".repeat(Math.max(0, scale + 1 - digits.length())) + digits;
        int point = digits.length() - scale;
        return (amount.signum() < 0 ? "-" : "") + digits.substring(0, point) + "." + digits.substring(point);
    }

    static Future<Void> stream(SqlConnection conn, BalanceQuery query, String ledger, String periodKey, Instant end,
                               boolean bom, HttpServerResponse response) {
        var stream = new Export(response, query, ledger, periodKey);
        return conn.prepare(query.sql()).compose(statement -> {
            Cursor cursor = statement.cursor(query.args());
            if (stream.aborted()) return statement.close();
            return cursor.read(BATCH_SIZE).compose(rows -> {
                if (stream.aborted()) return Future.succeededFuture();
                String suffix = periodKey == null ? "live-" + end.atOffset(ZoneOffset.UTC).toLocalDate() : periodKey;
                String filename = "ledger-trial-balance-" + ledger.replaceAll("[^A-Za-z0-9._-]", "_") + "-" + suffix + ".csv";
                response.setStatusCode(200).setChunked(true)
                        .putHeader("Content-Type", "text/csv; charset=utf-8")
                        .putHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"")
                        .putHeader("Cache-Control", "no-store")
                        .putHeader("X-Content-Type-Options", "nosniff");
                return stream.write(Buffer.buffer((bom ? UTF8_BOM : "") + HEADER))
                        .compose(ignored -> stream.batch(cursor, rows))
                        .compose(ignored -> stream.aborted() ? Future.succeededFuture() : response.end());
            }).eventually(cursor::close).eventually(statement::close);
        }).recover(cause -> {
            if (stream.aborted()) return Future.succeededFuture();
            if (response.headWritten()) response.reset();
            return Future.failedFuture(cause);
        });
    }

    private static final class Export {
        private final HttpServerResponse response;
        private final BalanceQuery query;
        private final String prefix;
        private boolean disconnected;
        private Promise<Void> waiting;

        private Export(HttpServerResponse response, BalanceQuery query, String ledger, String periodKey) {
            this.response = response;
            this.query = query;
            this.prefix = String.join(",", text(ledger), periodKey == null ? "LIVE" : "SNAPSHOT", text(periodKey));
            response.closeHandler(ignored -> abort());
            response.exceptionHandler(ignored -> abort());
        }

        private void abort() {
            disconnected = true;
            if (waiting != null) {
                response.drainHandler(null);
                waiting.tryComplete();
                waiting = null;
            }
        }

        private boolean aborted() {
            return disconnected || response.closed() || response.ended();
        }

        private Future<Void> batch(Cursor cursor, RowSet<Row> rows) {
            if (aborted() || rows.size() == 0) return Future.succeededFuture();
            var chunk = Buffer.buffer();
            rows.forEach(row -> chunk.appendString(render(query.decode(row))));
            return write(chunk).compose(ignored -> !aborted() && cursor.hasMore()
                    ? cursor.read(BATCH_SIZE).compose(next -> batch(cursor, next))
                    : Future.succeededFuture());
        }

        private Future<Void> write(Buffer chunk) {
            if (aborted()) return Future.succeededFuture();
            return response.write(chunk).compose(ignored -> {
                if (aborted() || !response.writeQueueFull()) return Future.succeededFuture();
                Promise<Void> drained = Promise.promise();
                waiting = drained;
                response.drainHandler(next -> {
                    response.drainHandler(null);
                    waiting = null;
                    drained.tryComplete();
                });
                return drained.future();
            });
        }

        private String render(Balance balance) {
            var amount = balance.amounts();
            int scale = balance.asset().scale();
            return row(prefix, text(balance.asset().code()), Integer.toString(scale), text(balance.accountCode()), text(balance.accountName()),
                    text(balance.accountType()), text(balance.normalSide().name()), amount.opening().toString(), amount.debit().toString(),
                    amount.credit().toString(), amount.closing().toString(), display(amount.opening(), scale), display(amount.debit(), scale),
                    display(amount.credit(), scale), display(amount.closing(), scale));
        }
    }
}
