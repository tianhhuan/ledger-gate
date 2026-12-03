package io.ledger.core.command;

import io.vertx.core.json.JsonObject;

public record ReverseTxCommand(String ledgerCode, String idempotencyKey, long originalTxId,
                               String memo, JsonObject metadata, String createdBy) {}
