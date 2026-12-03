package io.ledger.core.model;

import io.vertx.core.json.JsonObject;
import java.time.Instant;

public record Hold(long id, String ledgerCode, String idempotencyKey, long accountId, String assetCode,
                   long holdAmount, long settledAmount, HoldStatus status, String bizType, String bizRefId,
                   Long settleTxId, String payloadHash, String memo, JsonObject metadata,
                   Instant expiresAt, Instant createdAt, Instant updatedAt) {}
