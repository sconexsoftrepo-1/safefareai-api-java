package com.safefare.fleet.common.persistence;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * Timestamps are stored as UTC {@code datetime2(3)}. Values written by the application are truncated to
 * milliseconds so that an in-memory value always equals the stored value (relevant for keys such as
 * {@code alarms.alarm_time} and {@code device_positions.device_time}).
 */
public final class Times {

    private Times() {
    }

    public static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    public static Instant millis(Instant value) {
        return value == null ? null : value.truncatedTo(ChronoUnit.MILLIS);
    }

    /** UTC wall-clock value for binding a {@code datetime2} JDBC parameter. */
    public static LocalDateTime utc(Instant value) {
        return value == null ? null : LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    /** Reads a {@code datetime2} column value returned by JDBC as an instant (stored values are UTC). */
    public static Instant fromJdbc(Object value) {
        if (value instanceof Timestamp ts) {
            return ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
        }
        if (value instanceof LocalDateTime ldt) {
            return ldt.toInstant(ZoneOffset.UTC);
        }
        return null;
    }
}
