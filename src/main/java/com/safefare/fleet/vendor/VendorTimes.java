package com.safefare.fleet.vendor;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.regex.Pattern;

/**
 * Vendor date-time handling. API_EN.pdf states query times are "unified UTC format yyyy-MM-dd HH:mm:ss";
 * the zone is configurable ({@code fleet.vendor.time-zone}) until verified against live responses.
 * Recording file times (4.1) use the compact form yyyyMMddHHmmss.
 * Values the document shows in Java {@code Date.toString()} form with a zone abbreviation
 * (e.g. "Tue Oct 24 17:36:49 CST 2023") are ambiguous and are NOT parsed (returns null).
 */
public class VendorTimes {

    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern DATE_TIME_PATTERN = Pattern.compile("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}");
    private static final Pattern DATE_PATTERN = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final DateTimeFormatter COMPACT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final Pattern COMPACT_PATTERN = Pattern.compile("\\d{14}");

    private final ZoneId zone;

    public VendorTimes(ZoneId zone) {
        this.zone = zone;
    }

    public Instant parse(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim();
        try {
            if (DATE_TIME_PATTERN.matcher(v).matches()) {
                return LocalDateTime.parse(v, DATE_TIME).atZone(zone).toInstant();
            }
            if (DATE_PATTERN.matcher(v).matches()) {
                return LocalDate.parse(v).atStartOfDay(zone).toInstant();
            }
            if (COMPACT_PATTERN.matcher(v).matches()) {
                return LocalDateTime.parse(v, COMPACT).atZone(zone).toInstant();
            }
        } catch (DateTimeException e) {
            return null;
        }
        return null;
    }

    public String format(Instant instant) {
        return instant == null ? null : DATE_TIME.format(instant.truncatedTo(ChronoUnit.SECONDS).atZone(zone));
    }

    /** Calendar date in the vendor zone (reports 5.6 use whole days). */
    public LocalDate date(Instant instant) {
        return instant == null ? null : instant.atZone(zone).toLocalDate();
    }

    public ZoneId zone() {
        return zone;
    }
}
