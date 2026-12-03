package io.adminplatform.extension.gateway;

import java.math.BigInteger;

final class GwCsv {
    static final String UTF8_BOM = "\uFEFF";
    static final String CRLF = "\r\n";
    private static final BigInteger NANO_SCALE = BigInteger.TEN.pow(9);

    private GwCsv() {}

    static String formatNanoUsd(BigInteger nanoUsd) {
        if (nanoUsd == null) return "";
        boolean negative = nanoUsd.signum() < 0;
        BigInteger abs = negative ? nanoUsd.negate() : nanoUsd;
        BigInteger[] divRem = abs.divideAndRemainder(NANO_SCALE);
        String whole = divRem[0].toString();
        String frac = String.format("%09d", divRem[1].longValue());
        return (negative ? "-" : "") + whole + "." + frac;
    }

    static String sanitizeTextCell(String value) {
        if (value == null || value.isEmpty()) return "";
        String safe = value;
        if (hasDangerousLead(safe)) {
            safe = "'" + safe;
        }
        return escapeRfc4180(safe);
    }

    static String numericCell(Object value) {
        if (value == null) return "";
        return escapeRfc4180(value.toString());
    }

    static String row(String... cells) {
        return String.join(",", cells) + CRLF;
    }

    private static boolean hasDangerousLead(String value) {
        char first = value.charAt(0);
        if (isFormulaLead(first)) return true;
        int i = 0;
        while (i < value.length() && (value.charAt(i) == ' ' || value.charAt(i) == '\n')) {
            i++;
        }
        return i < value.length() && isFormulaLead(value.charAt(i));
    }

    private static boolean isFormulaLead(char c) {
        return c == '=' || c == '+' || c == '-' || c == '@' || c == '\t' || c == '\r';
    }

    private static String escapeRfc4180(String s) {
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0) {
            return '"' + s.replace("\"", "\"\"") + '"';
        }
        return s;
    }
}
