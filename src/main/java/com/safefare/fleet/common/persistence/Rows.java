package com.safefare.fleet.common.persistence;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

/** Typed column reads from {@code NamedParameterJdbcTemplate.queryForList} rows (SQL Server JDBC types). */
public final class Rows {

    private Rows() {
    }

    public static long id(Map<String, Object> row, String column) {
        return ((Number) row.get(column)).longValue();
    }

    public static Long lng(Map<String, Object> row, String column) {
        return row.get(column) instanceof Number n ? n.longValue() : null;
    }

    public static Integer integer(Map<String, Object> row, String column) {
        return row.get(column) instanceof Number n ? n.intValue() : null;
    }

    public static int count(Map<String, Object> row, String column) {
        return row.get(column) instanceof Number n ? n.intValue() : 0;
    }

    public static Short small(Map<String, Object> row, String column) {
        return row.get(column) instanceof Number n ? n.shortValue() : null;
    }

    public static Double dbl(Map<String, Object> row, String column) {
        return row.get(column) instanceof Number n ? n.doubleValue() : null;
    }

    public static Float flt(Map<String, Object> row, String column) {
        return row.get(column) instanceof Number n ? n.floatValue() : null;
    }

    public static BigDecimal decimal(Map<String, Object> row, String column) {
        Object o = row.get(column);
        if (o instanceof BigDecimal d) {
            return d;
        }
        return o instanceof Number n ? BigDecimal.valueOf(n.doubleValue()) : null;
    }

    public static String str(Map<String, Object> row, String column) {
        Object o = row.get(column);
        return o == null ? null : o.toString();
    }

    public static Boolean bool(Map<String, Object> row, String column) {
        Object o = row.get(column);
        if (o instanceof Boolean b) {
            return b;
        }
        return o instanceof Number n ? n.intValue() != 0 : null;
    }

    public static Instant instant(Map<String, Object> row, String column) {
        return Times.fromJdbc(row.get(column));
    }

    public static LocalDate date(Map<String, Object> row, String column) {
        Object o = row.get(column);
        if (o instanceof java.sql.Date d) {
            return d.toLocalDate();
        }
        if (o instanceof LocalDate d) {
            return d;
        }
        if (o instanceof java.sql.Timestamp ts) {
            return ts.toLocalDateTime().toLocalDate();
        }
        return null;
    }

    /** JDBC value for a {@code date} parameter. */
    public static java.sql.Date sqlDate(LocalDate value) {
        return value == null ? null : java.sql.Date.valueOf(value);
    }

    public static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    public static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
