package io.adminplatform.extension.gateway;

import java.math.BigInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GatewayCsvExportUnitTest {

    @Test
    void formatsNanoUsdLosslesslyWithBigInteger() {
        assertEquals("", GwCsv.formatNanoUsd(null));
        assertEquals("0.000000000", GwCsv.formatNanoUsd(BigInteger.ZERO));
        assertEquals("0.000000001", GwCsv.formatNanoUsd(BigInteger.ONE));
        assertEquals("1.250000000", GwCsv.formatNanoUsd(BigInteger.valueOf(1_250_000_000L)));
        assertEquals("-1.250000000", GwCsv.formatNanoUsd(BigInteger.valueOf(-1_250_000_000L)));
        assertEquals("-0.000012000", GwCsv.formatNanoUsd(BigInteger.valueOf(-12_000L)));

        // Exceeds Long.MAX_VALUE (9_223_372_036_854_775_807)
        BigInteger huge = new BigInteger("99999999999999999999123456789");
        assertEquals("99999999999999999999.123456789", GwCsv.formatNanoUsd(huge));
        assertEquals("-99999999999999999999.123456789", GwCsv.formatNanoUsd(huge.negate()));
    }

    @Test
    void sanitizesTextCellsAgainstFormulaInjectionAndFollowsRfc4180() {
        assertEquals("", GwCsv.sanitizeTextCell(null));
        assertEquals("", GwCsv.sanitizeTextCell(""));

        assertEquals("'=SUM(A1)", GwCsv.sanitizeTextCell("=SUM(A1)"));
        assertEquals("'+1", GwCsv.sanitizeTextCell("+1"));
        assertEquals("'-1", GwCsv.sanitizeTextCell("-1"));
        assertEquals("'@cmd", GwCsv.sanitizeTextCell("@cmd"));
        assertEquals("'\t=1", GwCsv.sanitizeTextCell("\t=1"));
        assertEquals("\"'\r=1\"", GwCsv.sanitizeTextCell("\r=1"));
        assertEquals("'  =SUM(A1)", GwCsv.sanitizeTextCell("  =SUM(A1)"));
        assertEquals("'  \t+1", GwCsv.sanitizeTextCell("  \t+1"));

        // Quotes, commas, and newlines per RFC 4180 + formula prefix
        assertEquals("\"'=HYPERLINK(\"\"http://evil\"\")\"",
                GwCsv.sanitizeTextCell("=HYPERLINK(\"http://evil\")"));
        assertEquals("\"hello, \"\"world\"\"\nline2\"",
                GwCsv.sanitizeTextCell("hello, \"world\"\nline2"));
        assertEquals("plain-project_01", GwCsv.sanitizeTextCell("plain-project_01"));
    }

    @Test
    void preservesNegativeNumericCellsWithoutFormulaPrefix() {
        assertEquals("", GwCsv.numericCell(null));
        assertEquals("-0.000012000", GwCsv.numericCell("-0.000012000"));
        assertEquals("-12000", GwCsv.numericCell(-12_000L));
        assertEquals("-500000000", GwCsv.numericCell(BigInteger.valueOf(-500_000_000L)));
        assertEquals("0.000000000", GwCsv.numericCell("0.000000000"));
    }

    @Test
    void joinsRowsWithCrlfAndBomConstant() {
        assertEquals("\uFEFF", GwCsv.UTF8_BOM);
        assertEquals("a,b,c\r\n", GwCsv.row("a", "b", "c"));
    }
}
