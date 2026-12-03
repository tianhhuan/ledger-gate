package io.ledger.core.command;

import io.ledger.core.model.HoldStatus;

public record HoldQuery(String ledgerCode, Long accountId, HoldStatus status, String bizType, String bizRefId, int page, int pageSize) {}
