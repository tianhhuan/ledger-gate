package io.ledger.core.command;

import io.vertx.core.json.JsonObject;
import java.util.List;

public record SettleHoldCommand(String ledgerCode, long holdId, String idempotencyKey, long settledAmount,
                                List<EntryCommand> counterpartEntries, String memo, JsonObject metadata, String createdBy) {}
