package io.ledger.core.model;

import io.vertx.core.json.JsonObject;
import java.time.Instant;

public record Account(long id, String ledgerCode, String accountCode, String name, String assetCode,
                      AccountType accountType, Direction normalSide, String ownerType, String ownerId,
                      long balance, long frozen, OverdraftPolicy overdraftPolicy, AccountStatus status,
                      JsonObject metadata, long version, Instant createdAt, Instant updatedAt) {}
