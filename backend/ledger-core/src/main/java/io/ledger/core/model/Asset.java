package io.ledger.core.model;

import java.time.Instant;

public record Asset(String assetCode, String name, int scale, String symbol, boolean enabled,
                    Instant createdAt, Instant updatedAt) {}
