package io.ledger.core.command;

public record RegisterAssetCommand(String assetCode, String name, int scale, String symbol) {}
