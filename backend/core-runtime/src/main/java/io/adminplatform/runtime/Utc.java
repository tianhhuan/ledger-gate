package io.adminplatform.runtime;

import java.time.Instant;
import java.time.format.DateTimeFormatterBuilder;

public final class Utc {
    private static final java.time.format.DateTimeFormatter FORMAT = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    private Utc() {}

    public static String format(Instant time) { return FORMAT.format(time); }
    public static String now() { return format(Instant.now()); }
}
