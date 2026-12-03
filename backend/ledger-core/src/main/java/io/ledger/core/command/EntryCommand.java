package io.ledger.core.command;

import io.ledger.core.model.Direction;

public record EntryCommand(long accountId, String assetCode, Direction direction, long amount) {}
