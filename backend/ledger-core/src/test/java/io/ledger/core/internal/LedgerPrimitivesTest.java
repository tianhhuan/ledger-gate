package io.ledger.core.internal;

import io.ledger.core.error.LedgerException;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static io.ledger.core.error.LedgerErrorCode.LEDGER_ARITHMETIC_OVERFLOW;
import static org.junit.jupiter.api.Assertions.*;

final class LedgerPrimitivesTest {
    @Test
    void hashNormalizesObjectKeysButPreservesArrayOrderAndLongPrecision() {
        var first = new JsonObject("{\"z\":0,\"a\":{\"y\":2,\"x\":1}}");
        var second = new JsonObject("{\"a\":{\"x\":1,\"y\":2},\"z\":0}");
        String hash = PayloadHash.hash(PayloadHash.metadata(first), List.of(Long.MAX_VALUE, 1L));
        assertTrue(hash.matches("[0-9a-f]{64}"));
        assertEquals(hash, PayloadHash.hash(PayloadHash.metadata(second), List.of(Long.MAX_VALUE, 1L)));
        assertNotEquals(hash, PayloadHash.hash(PayloadHash.metadata(second), List.of(1L, Long.MAX_VALUE)));
        assertNotEquals(hash, PayloadHash.hash(PayloadHash.metadata(second), List.of(Long.MAX_VALUE - 1, 1L)));
    }

    @Test
    void signedBoundsAndUtcMillisecondsAreExact() {
        assertEquals(Long.MAX_VALUE, LedgerSql.add(Long.MAX_VALUE - 1, 1));
        assertEquals(Long.MIN_VALUE, LedgerSql.add(Long.MIN_VALUE + 1, -1));
        assertEquals(LEDGER_ARITHMETIC_OVERFLOW,
                assertThrows(LedgerException.class, () -> LedgerSql.add(Long.MAX_VALUE, 1)).code());
        assertEquals(LEDGER_ARITHMETIC_OVERFLOW,
                assertThrows(LedgerException.class, () -> LedgerSql.add(Long.MIN_VALUE, -1)).code());
        assertEquals(LocalDateTime.parse("2026-11-30T08:01:02.123"),
                LedgerSql.utc(Instant.parse("2026-11-30T08:01:02.123999Z")));
    }
}
