package io.adminplatform.infra;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * Lightweight, dependency-free business ID generator.
 *
 * <p>Format: {@code <prefix><yyyyMMddHHmmssSSS (UTC)><nodeId><5-digit sequence>}.
 * Guarantees per-instance monotonicity (even under clock rollback), thread-safety, and randomized
 * sequence start/steps so total order volume cannot be inferred from consecutive IDs.
 */
public final class BizIdGenerator {
    private static final Pattern PREFIX_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,16}$");
    private static final Pattern NODE_PATTERN = Pattern.compile("^[A-Za-z0-9]{1,8}$");
    private static final DateTimeFormatter UTC_MILLIS =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS").withZone(ZoneOffset.UTC);
    private static final int MAX_SEQUENCE = 99_999;
    private static final int RANDOM_START_BOUND = 1_000;
    private static final int MAX_RANDOM_STEP = 4;

    private final String nodeId;
    private final Clock clock;
    private final Object lock = new Object();

    private long lastMillis = -1L;
    private int sequence = 0;

    public BizIdGenerator() {
        this(randomNodeId(), Clock.systemUTC());
    }

    public BizIdGenerator(String nodeId) {
        this(nodeId, Clock.systemUTC());
    }

    BizIdGenerator(String nodeId, Clock clock) {
        if (nodeId == null || !NODE_PATTERN.matcher(nodeId).matches()) {
            throw new IllegalArgumentException("nodeId must match [A-Za-z0-9]{1,8}");
        }
        this.nodeId = nodeId;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public String nodeId() {
        return nodeId;
    }

    /**
     * Generates a monotonically increasing, concurrency-safe business ID with the given prefix.
     */
    public String nextId(String prefix) {
        if (prefix == null || !PREFIX_PATTERN.matcher(prefix).matches()) {
            throw new IllegalArgumentException("prefix must match [A-Za-z0-9_-]{1,16}");
        }
        long effectiveMillis;
        int effectiveSeq;
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        synchronized (lock) {
            long now = clock.millis();
            effectiveMillis = Math.max(now, lastMillis);
            if (effectiveMillis == lastMillis) {
                sequence += 1 + rng.nextInt(MAX_RANDOM_STEP);
                if (sequence > MAX_SEQUENCE) {
                    effectiveMillis = lastMillis + 1;
                    lastMillis = effectiveMillis;
                    sequence = rng.nextInt(RANDOM_START_BOUND);
                }
            } else {
                lastMillis = effectiveMillis;
                sequence = rng.nextInt(RANDOM_START_BOUND);
            }
            effectiveSeq = sequence;
        }
        String timestamp = UTC_MILLIS.format(Instant.ofEpochMilli(effectiveMillis));
        return new StringBuilder(prefix.length() + 17 + nodeId.length() + 5)
                .append(prefix)
                .append(timestamp)
                .append(nodeId)
                .append(formatFiveDigits(effectiveSeq))
                .toString();
    }

    private static String formatFiveDigits(int value) {
        char[] buf = new char[5];
        int v = value;
        for (int i = 4; i >= 0; i--) {
            buf[i] = (char) ('0' + (v % 10));
            v /= 10;
        }
        return new String(buf);
    }

    private static String randomNodeId() {
        byte[] bytes = new byte[2];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
