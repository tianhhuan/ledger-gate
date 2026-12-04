package io.adminplatform.extension.ledger;

import io.adminplatform.api.ApiException;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static io.adminplatform.extension.ledger.LedgerPeriodCalculator.*;
import static io.adminplatform.extension.ledger.LedgerPeriodRepository.*;

final class LedgerPeriodService {
    record Selection(String ledger, Long periodId, String assetCode, Instant from, Instant to) {
        Selection {
            if (periodId != null && (from != null || to != null))
                throw ApiException.unprocessable("periodId", "Select a period or a time range");
            if (from != null && to != null && !from.isBefore(to))
                throw ApiException.unprocessable("to", "End time must follow start time");
        }
    }

    private final Pool pool;
    private final LedgerPeriodRepository repository;
    private final Map<String, Future<Void>> writes = new HashMap<>();

    LedgerPeriodService(Pool pool) {
        this.pool = pool;
        this.repository = new LedgerPeriodRepository(pool);
    }

    Future<JsonObject> list(String ledger, Type type, long page, int size) {
        return repository.list(ledger, type, page, size).map(result -> new JsonObject()
                .put("items", LedgerJson.array(result.items(), item -> periodJson(item, result.summaries().getOrDefault(item.id(), List.of()))))
                .put("total", result.total()).put("page", page).put("pageSize", size));
    }

    Future<JsonObject> close(JsonObject body, String actor) {
        String ledger = body.getString("ledgerCode");
        Type type = Type.valueOf(body.getString("periodType"));
        String key = body.getString("periodKey");
        return serialize(ledger, () -> {
            Instant now = now();
            Window window;
            try {
                window = window(type, key, now);
            } catch (IllegalArgumentException invalid) {
                throw ApiException.unprocessable("periodKey", invalid.getMessage());
            }
            return repository.close(ledger, type, key, window, body.getString("memo"), actor, now)
                    .map(result -> periodJson(result.period(), result.totals()));
        });
    }

    Future<Void> assertPeriodOpen(String ledger) {
        return repository.blockingPeriod(ledger).map(period -> {
            if (period != null) throw new ApiException(409, "LEDGER_PERIOD_CLOSED",
                    "Accounting period " + period.type() + " " + period.key() + " is closed");
            return null;
        });
    }

    <T> Future<T> post(String ledger, Supplier<Future<T>> action) {
        return serialize(ledger, () -> assertPeriodOpen(ledger).compose(ignored -> action.get()));
    }

    // All HTTP verticles share this service. Hold the ledger's turn across the facade's own transaction.
    private <T> Future<T> serialize(String ledger, Supplier<Future<T>> action) {
        var context = Vertx.currentContext();
        Promise<Void> done = Promise.promise();
        Future<Void> previous;
        synchronized (writes) {
            previous = writes.put(ledger, done.future());
        }
        Promise<T> result = Promise.promise();
        var ready = previous == null ? Future.<Void>succeededFuture() : previous;
        ready.onComplete(ignored -> context.runOnContext(next -> Future.succeededFuture()
                .compose(start -> action.get()).onComplete(outcome -> {
                    synchronized (writes) {
                        writes.remove(ledger, done.future());
                    }
                    done.complete();
                    result.handle(outcome);
                })));
        return result.future();
    }

    Future<JsonObject> trial(Selection selection) {
        Instant generated = now();
        if (selection.periodId() == null) {
            Instant end = selection.to() == null ? generated : selection.to();
            return live(selection.ledger(), selection.assetCode(), selection.from(), end).read(pool)
                    .map(rows -> trialJson(selection.ledger(), null, selection.from(), end, generated, rows));
        }
        return pool.withTransaction(conn -> repository.find(conn, selection.ledger(), selection.periodId()).compose(period ->
                snapshot(period.id(), selection.assetCode()).read(conn).compose(rows ->
                        summaries(conn, List.of(period.id())).map(summary -> trialJson(selection.ledger(),
                                periodJson(period, summary.getOrDefault(period.id(), List.of())),
                                period.window().start(), period.window().end(), generated, rows)))));
    }

    Future<Void> export(Selection selection, boolean bom, HttpServerResponse response) {
        return pool.withConnection(conn -> {
            if (selection.periodId() == null) {
                Instant end = selection.to() == null ? now() : selection.to();
                return LedgerCsv.stream(conn, live(selection.ledger(), selection.assetCode(), selection.from(), end),
                        selection.ledger(), null, end, bom, response);
            }
            return repository.find(conn, selection.ledger(), selection.periodId()).compose(period ->
                    LedgerCsv.stream(conn, snapshot(period.id(), selection.assetCode()), selection.ledger(),
                            period.key(), period.window().end(), bom, response));
        });
    }

    private static JsonObject trialJson(String ledger, JsonObject period, Instant from, Instant to, Instant generated, List<Balance> rows) {
        var totals = totals(rows);
        return new JsonObject().put("ledgerCode", ledger).put("source", period == null ? "LIVE" : "SNAPSHOT")
                .put("period", period)
                .put("from", period == null ? timestamp(from) : period.getString("periodStart"))
                .put("to", period == null ? timestamp(to) : period.getString("periodEnd"))
                .put("generatedAt", LedgerJson.utc(generated)).put("balanced", balanced(totals))
                .put("assetTotals", LedgerJson.array(totals, LedgerPeriodService::totalJson))
                .put("items", LedgerJson.array(rows, LedgerPeriodService::balanceJson));
    }

    private static JsonObject periodJson(Period period, List<Total> totals) {
        return new JsonObject().put("id", Long.toString(period.id())).put("ledgerCode", period.ledger())
                .put("periodType", period.type().name()).put("periodKey", period.key()).put("status", period.status())
                .put("periodStart", LedgerJson.utc(period.window().start())).put("periodEnd", LedgerJson.utc(period.window().end()))
                .put("accountCount", period.accountCount()).put("entryCount", period.entryCount()).put("balanced", period.balanced())
                .put("memo", period.memo()).put("closedBy", period.actor()).put("closedAt", LedgerJson.utc(period.closedAt()))
                .put("assetSummaries", LedgerJson.array(totals, LedgerPeriodService::totalJson));
    }

    private static JsonObject totalJson(Total total) {
        return new JsonObject().put("assetCode", total.asset().code()).put("scale", total.asset().scale())
                .put("symbol", total.asset().symbol()).put("balanced", total.balanced())
                .put("openingDebitNormal", total.openingDebit().toString()).put("openingCreditNormal", total.openingCredit().toString())
                .put("periodDebit", total.debit().toString()).put("periodCredit", total.credit().toString())
                .put("closingDebitNormal", total.closingDebit().toString()).put("closingCreditNormal", total.closingCredit().toString());
    }

    private static JsonObject balanceJson(Balance balance) {
        var amounts = balance.amounts();
        return new JsonObject().put("accountId", Long.toString(balance.accountId())).put("accountCode", balance.accountCode())
                .put("accountName", balance.accountName()).put("assetCode", balance.asset().code())
                .put("accountType", balance.accountType()).put("normalSide", balance.normalSide().name())
                .put("openingBalance", amounts.opening().toString()).put("periodDebit", amounts.debit().toString())
                .put("periodCredit", amounts.credit().toString()).put("closingBalance", amounts.closing().toString());
    }

    private static String timestamp(Instant value) {
        if (value == null) return null;
        return value.getNano() % 1_000_000 == 0 ? LedgerJson.utc(value) : value.toString();
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }
}
