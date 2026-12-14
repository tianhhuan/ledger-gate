package io.adminplatform.extension.ledger;

import io.ledger.core.model.Direction;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

import static io.adminplatform.extension.ledger.LedgerPeriodCalculator.*;
import static org.junit.jupiter.api.Assertions.*;

final class LedgerPeriodRepositoryTest {
    @Test void buildsMultiRowBalanceInsertSqlAndFlattenedArgs() {
        var asset = new Asset("POINT", 0, "P");
        var first = new Balance(11L, "wallet", "Wallet", "ASSET", Direction.DEBIT, asset,
                new Amounts(new BigInteger("70"), new BigInteger("18000000000000000000"),
                        new BigInteger("9000000000000000000"), new BigInteger("9000000000000000070")), 3L);
        var second = new Balance(12L, "zero-001", "Zero", "ASSET", Direction.DEBIT, asset,
                new Amounts(BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO), 0L);

        String sql = LedgerPeriodRepository.balanceInsertSql(2);
        assertTrue(sql.contains("VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?), (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"));

        var args = LedgerPeriodRepository.balanceInsertArgs(99L, "period-ledger", List.of(first, second));
        assertEquals(24, args.size());
        assertEquals(99L, args.getLong(0));
        assertEquals("period-ledger", args.getString(1));
        assertEquals(11L, args.getLong(2));
        assertEquals(new BigDecimal("9000000000000000070"), args.getBigDecimal(11));
        assertEquals(99L, args.getLong(12));
        assertEquals(12L, args.getLong(14));
        assertEquals("zero-001", args.getString(15));
        assertEquals(BigDecimal.ZERO, args.getBigDecimal(23));
    }
}
