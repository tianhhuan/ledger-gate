package io.ledger.core.internal;

import io.ledger.core.model.*;
import io.vertx.sqlclient.Row;

import static io.ledger.core.internal.LedgerSql.instant;

final class LedgerRows {
    private LedgerRows() {}

    static Asset asset(Row row) {
        return new Asset(row.getString("asset_code"), row.getString("name"), row.getInteger("scale"),
                row.getString("symbol"), row.getBoolean("enabled"), instant(row, "created_at"), instant(row, "updated_at"));
    }

    static Account account(Row row) {
        return new Account(row.getLong("id"), row.getString("ledger_code"), row.getString("account_code"),
                row.getString("name"), row.getString("asset_code"), AccountType.valueOf(row.getString("account_type")),
                Direction.valueOf(row.getString("normal_side")), row.getString("owner_type"), row.getString("owner_id"),
                row.getLong("balance"), row.getLong("frozen"), OverdraftPolicy.valueOf(row.getString("overdraft_policy")),
                AccountStatus.valueOf(row.getString("status")), row.getJsonObject("metadata_json"), row.getLong("version"),
                instant(row, "created_at"), instant(row, "updated_at"));
    }

    static LedgerTx transaction(Row row) {
        return new LedgerTx(row.getLong("id"), row.getString("ledger_code"), row.getString("idempotency_key"),
                TxType.valueOf(row.getString("tx_type")), row.getString("biz_type"), row.getString("biz_ref_id"),
                row.getLong("reversal_of_tx_id"), row.getString("payload_hash"), row.getString("memo"),
                row.getJsonObject("metadata_json"), row.getString("created_by"), instant(row, "posted_at"),
                row.getColumnIndex("reversed_by_tx_id") < 0 ? null : row.getLong("reversed_by_tx_id"));
    }

    static LedgerEntry entry(Row row) {
        return new LedgerEntry(row.getLong("id"), row.getLong("tx_id"), row.getString("ledger_code"),
                row.getLong("account_id"), row.getString("asset_code"), Direction.valueOf(row.getString("direction")),
                row.getLong("amount"), row.getLong("balance_after"), instant(row, "created_at"));
    }

    static StatementEntry statement(Row row) {
        return new StatementEntry(entry(row), TxType.valueOf(row.getString("tx_type")), row.getString("biz_type"),
                row.getString("biz_ref_id"), row.getString("memo"));
    }

    static Hold hold(Row row) {
        return new Hold(row.getLong("id"), row.getString("ledger_code"), row.getString("idempotency_key"),
                row.getLong("account_id"), row.getString("asset_code"), row.getLong("hold_amount"),
                row.getLong("settled_amount"), HoldStatus.valueOf(row.getString("status")), row.getString("biz_type"),
                row.getString("biz_ref_id"), row.getLong("settle_tx_id"), row.getString("payload_hash"),
                row.getString("memo"), row.getJsonObject("metadata_json"), instant(row, "expires_at"),
                instant(row, "created_at"), instant(row, "updated_at"));
    }
}
