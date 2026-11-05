package com.safefare.fleet.common.api;

import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Times;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

/**
 * Query time windows for locally stored data. A missing {@code from} defaults to {@code to - defaultSpan},
 * a missing {@code to} to now. Days are UTC days.
 */
public final class TimeRanges {

    public record Range(Instant from, Instant to) {
        public long days() {
            return Math.max(1, Duration.between(from, to).toDays() + 1);
        }
    }

    private TimeRanges() {
    }

    public static Range of(Instant from, Instant to, Duration defaultSpan, Duration maxSpan) {
        Instant end = to == null ? Times.now() : Times.millis(to);
        Instant start = from == null ? end.minus(defaultSpan) : Times.millis(from);
        if (!start.isBefore(end)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "from must be before to");
        }
        if (start.plus(maxSpan).isBefore(end)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "The time range may not exceed " + maxSpan.toDays() + " days");
        }
        return new Range(start, end);
    }

    /** From the start of today (UTC) until now. */
    public static Range today() {
        Instant now = Times.now();
        return new Range(LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toInstant(), now);
    }

    public static Instant startOf(LocalDate day) {
        return day.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    public static LocalDate todayUtc() {
        return LocalDate.now(ZoneOffset.UTC);
    }
}
