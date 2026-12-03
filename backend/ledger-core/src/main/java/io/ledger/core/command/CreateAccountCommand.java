package io.ledger.core.command;

import io.ledger.core.model.AccountType;
import io.ledger.core.model.OverdraftPolicy;
import io.ledger.core.model.Direction;
import io.vertx.core.json.JsonObject;

public record CreateAccountCommand(String ledgerCode, String accountCode, String name, String assetCode,
                                   AccountType accountType, Direction normalSide, String ownerType, String ownerId,
                                   OverdraftPolicy overdraftPolicy, JsonObject metadata) {}
