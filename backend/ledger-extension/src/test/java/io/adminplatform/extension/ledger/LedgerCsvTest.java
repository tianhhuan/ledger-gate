package io.adminplatform.extension.ledger;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class LedgerCsvTest {
    @Test void writesBomAndRfc4180CellsWithCrLf() {
        assertArrayEquals(new byte[] {(byte) 0xef, (byte) 0xbb, (byte) 0xbf}, LedgerCsv.UTF8_BOM.getBytes(StandardCharsets.UTF_8));
        assertEquals("\"账本,\"\"科目\"\"\n名称\",42\r\n", LedgerCsv.row(LedgerCsv.text("账本,\"科目\"\n名称"), "42"));
    }

    @Test void protectsTextCellsWithFormulaPrefixes() {
        for (String input : new String[] {"=1+1", "+1", "-1", "@A1", "  =1", "\t=1", " \tplain", "\u00a0=1"})
            assertEquals("'" + input, LedgerCsv.text(input));
        assertEquals("\"'\n =1\"", LedgerCsv.text("\n =1"));
        assertEquals("\"'\rplain\"", LedgerCsv.text("\rplain"));
        assertEquals(" ordinary", LedgerCsv.text(" ordinary"));
    }

    @Test void formatsNumericColumnsWithoutLosingPrecisionOrTreatingNegativesAsText() {
        assertEquals("-42", LedgerCsv.display(BigInteger.valueOf(-42), 0));
        assertEquals("-0.000000001", LedgerCsv.display(BigInteger.valueOf(-1), 9));
        assertEquals("18446744073709551616.123456789",
                LedgerCsv.display(new BigInteger("18446744073709551616123456789"), 9));
    }
}
