package io.ledger.core.service;

import io.ledger.core.command.CreateHoldCommand;
import io.ledger.core.command.HoldQuery;
import io.ledger.core.command.SettleHoldCommand;
import io.ledger.core.command.VoidHoldCommand;
import io.ledger.core.model.Hold;
import io.ledger.core.model.Page;
import io.vertx.core.Future;

public interface LedgerHoldService {
    Future<Hold> createHold(CreateHoldCommand command);
    Future<Hold> settleHold(SettleHoldCommand command);
    Future<Hold> voidHold(VoidHoldCommand command);
    Future<Hold> getHold(long holdId);
    Future<Hold> getHold(String ledgerCode, long holdId);
    Future<Page<Hold>> listHolds(HoldQuery query);
    Future<Integer> expireOverdueHolds(int batchSize);
}
