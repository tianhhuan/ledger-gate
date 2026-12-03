package io.ledger.core.command;

import io.ledger.core.model.TxType;
import io.vertx.core.json.JsonObject;
import java.util.List;

public record PostTxCommand(String ledgerCode, String idempotencyKey, TxType txType, List<EntryCommand> entries,
                            String bizType, String bizRefId, String memo, JsonObject metadata, String createdBy) {}
