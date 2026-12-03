package io.ledger.core.command;

import io.vertx.core.json.JsonObject;
import java.time.Instant;

public record CreateHoldCommand(String ledgerCode, String idempotencyKey, long accountId, String assetCode,
                                long holdAmount, Instant expiresAt, String bizType, String bizRefId, String memo, JsonObject metadata) {}
