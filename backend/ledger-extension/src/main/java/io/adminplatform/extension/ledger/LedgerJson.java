package io.adminplatform.extension.ledger;

import io.ledger.core.model.*;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.math.BigInteger;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.List;
import java.util.function.Function;

final class LedgerJson {
    private static final DateTimeFormatter UTC_MILLIS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    private LedgerJson() {}

    static String utc(Instant timestamp) {
        return UTC_MILLIS.format(timestamp);
    }

    static <T> JsonArray array(List<T> items, Function<T, JsonObject> encode) {
        return new JsonArray(items.stream().map(encode).toList());
    }

    static <T> JsonObject page(Page<T> page, Function<T, JsonObject> encode) {
        return new JsonObject().put("items", array(page.items(), encode)).put("total", page.total())
                .put("page", page.page()).put("pageSize", page.pageSize());
    }

    static JsonObject asset(Asset asset) {
        return new JsonObject().put("assetCode", asset.assetCode()).put("name", asset.name())
                .put("scale", asset.scale()).put("symbol", asset.symbol()).put("enabled", asset.enabled());
    }

    static JsonObject account(Account account) {
        var json = new JsonObject().put("id", Long.toString(account.id())).put("ledgerCode", account.ledgerCode())
                .put("accountCode", account.accountCode()).put("name", account.name()).put("assetCode", account.assetCode())
                .put("accountType", account.accountType().name()).put("normalSide", account.normalSide().name())
                .put("overdraftPolicy", account.overdraftPolicy().name()).put("status", account.status().name())
                .put("balance", Long.toString(account.balance())).put("frozen", Long.toString(account.frozen()))
                .put("available", BigInteger.valueOf(account.balance()).subtract(BigInteger.valueOf(account.frozen())).toString())
                .put("createdAt", utc(account.createdAt()));
        optional(json, "ownerType", account.ownerType());
        optional(json, "ownerId", account.ownerId());
        return json;
    }

    static JsonObject statement(StatementEntry row) {
        LedgerEntry entry = row.entry();
        var json = new JsonObject().put("id", Long.toString(entry.id())).put("txId", Long.toString(entry.txId()))
                .put("txType", row.txType().name()).put("direction", entry.direction().name())
                .put("amount", Long.toString(entry.amount())).put("balanceAfter", Long.toString(entry.balanceAfter()))
                .put("createdAt", utc(entry.createdAt()));
        optional(json, "bizType", row.bizType());
        optional(json, "bizRefId", row.bizRefId());
        optional(json, "memo", responseMemo(row.memo()));
        return json;
    }

    static JsonObject transaction(LedgerTx tx) {
        var json = new JsonObject().put("id", Long.toString(tx.id())).put("ledgerCode", tx.ledgerCode())
                .put("txType", tx.txType().name()).put("idempotencyKey", tx.idempotencyKey()).put("createdAt", utc(tx.postedAt()));
        optional(json, "bizType", tx.bizType());
        optional(json, "bizRefId", tx.bizRefId());
        optional(json, "memo", responseMemo(tx.memo()));
        optional(json, "reversalOfTxId", tx.reversalOfTxId());
        optional(json, "reversedByTxId", tx.reversedByTxId());
        return json;
    }

    // Posting rules accept 512 characters while the transaction and statement schemas expose 500.
    private static String responseMemo(String memo) {
        if (memo == null || memo.codePointCount(0, memo.length()) <= 500) return memo;
        return memo.substring(0, memo.offsetByCodePoints(0, 500));
    }

    static JsonObject posting(Posting posting) {
        LedgerTx tx = posting.transaction();
        var entries = new JsonArray();
        Object memos = tx.metadata() == null ? null : tx.metadata().getValue("_entryMemos");
        for (LedgerEntry entry : posting.entries()) {
            var json = new JsonObject().put("id", Long.toString(entry.id())).put("accountId", Long.toString(entry.accountId()))
                    .put("assetCode", entry.assetCode()).put("direction", entry.direction().name())
                    .put("amount", Long.toString(entry.amount())).put("balanceAfter", Long.toString(entry.balanceAfter()))
                    .put("createdAt", utc(entry.createdAt()));
            if (memos instanceof JsonArray notes && entries.size() < notes.size()
                    && notes.getValue(entries.size()) instanceof String memo) json.put("memo", responseMemo(memo));
            entries.add(json);
        }
        return transaction(tx).put("entries", entries);
    }

    static JsonObject hold(Hold hold) {
        var json = new JsonObject().put("id", Long.toString(hold.id())).put("ledgerCode", hold.ledgerCode())
                .put("accountId", Long.toString(hold.accountId())).put("assetCode", hold.assetCode())
                .put("status", hold.status().name()).put("holdAmount", Long.toString(hold.holdAmount()))
                .put("settledAmount", Long.toString(hold.settledAmount())).put("expiresAt", utc(hold.expiresAt()))
                .put("createdAt", utc(hold.createdAt()));
        optional(json, "bizType", hold.bizType());
        optional(json, "bizRefId", hold.bizRefId());
        optional(json, "memo", hold.memo());
        optional(json, "settleTxId", hold.settleTxId());
        return json;
    }

    static JsonObject reconciliation(ReconcileReport report) {
        return new JsonObject().put("balanced", report.balanced()).put("checkedAt", utc(Instant.now()))
                .put("trialBalanceResults", array(report.trialBalances(), row -> new JsonObject()
                        .put("assetCode", row.assetCode()).put("totalDebit", row.debit().toString())
                        .put("totalCredit", row.credit().toString()).put("diff", row.debit().subtract(row.credit()).toString())))
                .put("balanceMismatches", array(report.balanceMismatches(), LedgerJson::mismatch))
                .put("frozenMismatches", array(report.frozenMismatches(), LedgerJson::mismatch));
    }

    private static JsonObject mismatch(ReconcileReport.AccountMismatch row) {
        return new JsonObject().put("accountId", Long.toString(row.accountId())).put("assetCode", row.assetCode())
                .put("expected", row.expected().toString()).put("actual", Long.toString(row.actual()))
                .put("diff", BigInteger.valueOf(row.actual()).subtract(row.expected()).toString());
    }

    private static void optional(JsonObject json, String field, Object value) {
        if (value != null) json.put(field, value.toString());
    }
}
