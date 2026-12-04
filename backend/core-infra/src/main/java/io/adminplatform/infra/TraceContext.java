package io.adminplatform.infra;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

public record TraceContext(String traceId, String spanId, String flags) {
    private static final Pattern TRACEPARENT = Pattern.compile(
            "([0-9a-f]{2})-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})");
    private static final String ZERO_TRACE = "0".repeat(32);
    private static final String ZERO_SPAN = "0".repeat(16);
    private static final SecureRandom RANDOM = new SecureRandom();
    public static final String HEADER = "traceparent";

    public static TraceContext start(String inbound) {
        if (inbound != null && inbound.length() == 55) {
            var match = TRACEPARENT.matcher(inbound);
            if (match.matches() && !"ff".equals(match.group(1)) && !ZERO_TRACE.equals(match.group(2))
                    && !ZERO_SPAN.equals(match.group(3))) {
                String span;
                do {
                    span = randomHex(8, ZERO_SPAN);
                } while (span.equals(match.group(3)));
                return new TraceContext(match.group(2), span, match.group(4));
            }
        }
        return new TraceContext(randomHex(16, ZERO_TRACE), randomHex(8, ZERO_SPAN), "01");
    }

    public String traceparent() {
        return "00-" + traceId + "-" + spanId + "-" + flags;
    }

    public static String persistenceRequestId(String requestId) {
        return requestId != null && !requestId.isBlank() && requestId.length() <= 64
                ? requestId : UUID.randomUUID().toString();
    }

    private static String randomHex(int size, String zero) {
        byte[] bytes = new byte[size];
        String hex;
        do {
            RANDOM.nextBytes(bytes);
            hex = HexFormat.of().formatHex(bytes);
        } while (hex.equals(zero));
        return hex;
    }
}
