package io.ledger.core.command;

import io.ledger.core.model.AccountType;
import io.ledger.core.model.AccountStatus;

public record AccountQuery(String ledgerCode, String assetCode, AccountType accountType, String ownerType,
                           String ownerId, AccountStatus status, String keyword, int page, int pageSize) {}
