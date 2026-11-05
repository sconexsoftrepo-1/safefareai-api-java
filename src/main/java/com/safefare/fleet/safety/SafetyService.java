package com.safefare.fleet.safety;

import com.safefare.fleet.alert.AlertRepository;
import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.alert.AlertSql;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Safety Analytics Dashboard, Driver and Vehicle Safety Scores, Driver Safety History.
 * <p>
 * Score (0-100) for a period: penalty points per alarm by severity (1 severe = 10, 2 moderate = 5, 3 general = 2,
 * 4 notice = 1), normalised per 100 km driven with a floor of 100 km so that short distances do not inflate the
 * penalty: {@code score = max(0, 100 - penalty * 100 / max(distanceKm, 100))}. Grades: A >= 90, B >= 75, C >= 60, D below.
 */
@Service
public class SafetyService {

    private static final Duration DEFAULT_RANGE = Duration.ofDays(30);
    private static final Duration MAX_RANGE = Duration.ofDays(366);
    private static final BigDecimal MIN_DISTANCE = BigDecimal.valueOf(100);

    public record Totals(int total, int open, int resolved, int dismissed, int ai, int routine, int severe,
                         Double avgResolutionMinutes) {
    }

    public record Count(String key, String label, int count) {
    }

    public record DayCount(LocalDate day, int count, int severe) {
    }

    public record Ranked(long id, String name, int count, int penaltyPoints) {
    }

    public record AnalyticsDto(Instant from, Instant to, Totals totals, List<Count> bySeverity, List<Count> byType,
                               List<DayCount> byDay, List<Count> byHour, List<Ranked> topVehicles, List<Ranked> topDrivers) {
    }

    public record ScoreDto(long id, String name, int alarmCount, int severeCount, int penaltyPoints, BigDecimal distanceKm,
                           int tripCount, BigDecimal score, String grade) {
    }

    public record DriverScoreDto(Instant from, Instant to, ScoreDto score, List<Count> byType) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final AlertRepository alerts;

    public SafetyService(NamedParameterJdbcTemplate jdbc, AlertRepository alerts) {
        this.jdbc = jdbc;
        this.alerts = alerts;
    }

    /** Default last 30 days, at most 366 days. */
    @Transactional(readOnly = true)
    public AnalyticsDto analytics(long tenantId, Instant from, Instant to) {
        TimeRanges.Range range = TimeRanges.of(from, to, DEFAULT_RANGE, MAX_RANGE);
        MapSqlParameterSource p = params(tenantId, range);
        String where = AlertSql.FROM + " WHERE (:tenantId = 0 OR a.tenant_id = :tenantId) AND a.alarm_time >= :from AND a.alarm_time < :to"
                + AlertSql.SAFETY_ONLY;
        Map<String, Object> t = jdbc.queryForMap("""
                SELECT COUNT(*) AS total,
                       SUM(CASE WHEN a.handling_status IN""" + AlertSql.OPEN_STATUSES + """
                 THEN 1 ELSE 0 END) AS open_count,
                       SUM(CASE WHEN a.handling_status = 'RESOLVED' THEN 1 ELSE 0 END) AS resolved,
                       SUM(CASE WHEN a.handling_status = 'DISMISSED' THEN 1 ELSE 0 END) AS dismissed,
                       SUM(CASE WHEN t.category = 3 THEN 0 ELSE 1 END) AS ai,
                       SUM(CASE WHEN t.category = 3 THEN 1 ELSE 0 END) AS routine,
                       SUM(CASE WHEN a.severity = 1 THEN 1 ELSE 0 END) AS severe,
                       AVG(CASE WHEN a.handled_at IS NOT NULL THEN CAST(DATEDIFF(SECOND, a.alarm_time, a.handled_at) AS float) / 60 END)
                           AS avg_resolution
                """ + where, p);
        Double avg = Rows.dbl(t, "avg_resolution");
        Totals totals = new Totals(Rows.count(t, "total"), Rows.count(t, "open_count"), Rows.count(t, "resolved"),
                Rows.count(t, "dismissed"), Rows.count(t, "ai"), Rows.count(t, "routine"), Rows.count(t, "severe"),
                avg == null ? null : Math.round(avg * 10) / 10.0);
        List<Count> bySeverity = jdbc.queryForList("SELECT a.severity, COUNT(*) AS n" + where
                        + " GROUP BY a.severity ORDER BY a.severity", p).stream()
                .map(r -> new Count(String.valueOf(Rows.small(r, "severity")), severityLabel(Rows.small(r, "severity")),
                        Rows.count(r, "n"))).toList();
        List<Count> byType = jdbc.queryForList("SELECT a.alarm_type_id, t.label, COUNT(*) AS n" + where
                        + " GROUP BY a.alarm_type_id, t.label ORDER BY n DESC OFFSET 0 ROWS FETCH NEXT 10 ROWS ONLY", p).stream()
                .map(r -> new Count(String.valueOf(Rows.integer(r, "alarm_type_id")), Rows.str(r, "label"), Rows.count(r, "n")))
                .toList();
        List<DayCount> byDay = jdbc.queryForList("""
                SELECT CAST(a.alarm_time AS date) AS day, COUNT(*) AS n, SUM(CASE WHEN a.severity = 1 THEN 1 ELSE 0 END) AS severe
                """ + where + " GROUP BY CAST(a.alarm_time AS date) ORDER BY day", p).stream()
                .map(r -> new DayCount(Rows.date(r, "day"), Rows.count(r, "n"), Rows.count(r, "severe"))).toList();
        List<Count> byHour = jdbc.queryForList("SELECT DATEPART(HOUR, a.alarm_time) AS h, COUNT(*) AS n" + where
                        + " GROUP BY DATEPART(HOUR, a.alarm_time) ORDER BY h", p).stream()
                .map(r -> new Count(String.valueOf(Rows.integer(r, "h")), String.format("%02d:00", Rows.integer(r, "h")),
                        Rows.count(r, "n"))).toList();
        List<Ranked> topVehicles = jdbc.queryForList("SELECT a.device_id AS k, d.name, COUNT(*) AS n, SUM(" + AlertSql.PENALTY
                        + ") AS penalty" + where + " GROUP BY a.device_id, d.name ORDER BY penalty DESC, n DESC"
                        + " OFFSET 0 ROWS FETCH NEXT 5 ROWS ONLY", p).stream()
                .map(SafetyService::ranked).toList();
        List<Ranked> topDrivers = jdbc.queryForList("SELECT r.id AS k, r.name, COUNT(*) AS n, SUM(" + AlertSql.PENALTY
                        + ") AS penalty" + where + " AND r.id IS NOT NULL GROUP BY r.id, r.name ORDER BY penalty DESC, n DESC"
                        + " OFFSET 0 ROWS FETCH NEXT 5 ROWS ONLY", p).stream()
                .map(SafetyService::ranked).toList();
        return new AnalyticsDto(range.from(), range.to(), totals, bySeverity, byType, byDay, byHour, topVehicles, topDrivers);
    }

    /** Scores of every active vehicle, lowest (riskiest) first. */
    @Transactional(readOnly = true)
    public Page<ScoreDto> vehicleScores(long tenantId, Instant from, Instant to, int pageNumber, int pageSize) {
        TimeRanges.Range range = TimeRanges.of(from, to, DEFAULT_RANGE, MAX_RANGE);
        List<ScoreDto> all = jdbc.queryForList("""
                WITH al AS (SELECT a.device_id AS k, COUNT(*) AS n, SUM(CASE WHEN a.severity = 1 THEN 1 ELSE 0 END) AS severe,
                                   SUM(""" + AlertSql.PENALTY + """
                ) AS penalty
                            FROM dbo.alarms a WHERE (:tenantId = 0 OR a.tenant_id = :tenantId) AND a.alarm_time >= :from AND a.alarm_time < :to
                """ + AlertSql.SAFETY_ONLY + """

                            GROUP BY a.device_id),
                     tr AS (SELECT device_id AS k, SUM(distance_km) AS km, COUNT(*) AS trips FROM dbo.trips
                            WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND start_time >= :from AND start_time < :to GROUP BY device_id)
                SELECT d.id, d.name, al.n, al.severe, al.penalty, tr.km, tr.trips
                FROM dbo.devices d LEFT JOIN al ON al.k = d.id LEFT JOIN tr ON tr.k = d.id
                WHERE (:tenantId = 0 OR d.tenant_id = :tenantId) AND d.deleted_at IS NULL
                """, params(tenantId, range)).stream().map(SafetyService::score)
                .sorted(Comparator.comparing(ScoreDto::score).thenComparing(ScoreDto::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
        return PageRequests.slice(all, pageNumber, pageSize);
    }

    /** Scores of every active driver (alarms attributed through vehicle assignments), lowest first. */
    @Transactional(readOnly = true)
    public Page<ScoreDto> driverScores(long tenantId, Instant from, Instant to, int pageNumber, int pageSize) {
        TimeRanges.Range range = TimeRanges.of(from, to, DEFAULT_RANGE, MAX_RANGE);
        List<ScoreDto> all = jdbc.queryForList(driverScoreSql(false), params(tenantId, range)).stream()
                .map(SafetyService::score)
                .sorted(Comparator.comparing(ScoreDto::score).thenComparing(ScoreDto::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
        return PageRequests.slice(all, pageNumber, pageSize);
    }

    @Transactional(readOnly = true)
    public DriverScoreDto driverScore(long tenantId, long driverId, Instant from, Instant to) {
        TimeRanges.Range range = TimeRanges.of(from, to, DEFAULT_RANGE, MAX_RANGE);
        MapSqlParameterSource p = params(tenantId, range).addValue("driverId", driverId);
        ScoreDto score = jdbc.queryForList(driverScoreSql(true), p).stream().map(SafetyService::score).findFirst()
                .orElseThrow(() -> ApiException.notFound("Driver"));
        List<Count> byType = jdbc.queryForList("SELECT a.alarm_type_id, t.label, COUNT(*) AS n" + AlertSql.FROM + """
                 WHERE (:tenantId = 0 OR a.tenant_id = :tenantId) AND a.alarm_time >= :from AND a.alarm_time < :to AND r.id = :driverId
                """ + AlertSql.SAFETY_ONLY + """

                 GROUP BY a.alarm_type_id, t.label ORDER BY n DESC
                """, p).stream()
                .map(r -> new Count(String.valueOf(Rows.integer(r, "alarm_type_id")), Rows.str(r, "label"), Rows.count(r, "n")))
                .toList();
        return new DriverScoreDto(range.from(), range.to(), score, byType);
    }

    /** Driver safety-event history (default last 30 days). */
    @Transactional(readOnly = true)
    public Page<AlertRow> driverEvents(long tenantId, long driverId, Instant from, Instant to, int pageNumber, int pageSize) {
        TimeRanges.Range range = TimeRanges.of(from, to, DEFAULT_RANGE, MAX_RANGE);
        return alerts.searchSafety(tenantId, new AlertRepository.Query(range.from(), range.to(), null, null, null, null, driverId,
                null, null, null, pageNumber, pageSize));
    }

    private static String driverScoreSql(boolean single) {
        return """
                WITH al AS (SELECT r.id AS k, COUNT(*) AS n, SUM(CASE WHEN a.severity = 1 THEN 1 ELSE 0 END) AS severe,
                                   SUM(""" + AlertSql.PENALTY + ") AS penalty" + AlertSql.FROM + """
                             WHERE (:tenantId = 0 OR a.tenant_id = :tenantId) AND a.alarm_time >= :from AND a.alarm_time < :to AND r.id IS NOT NULL
                """ + AlertSql.SAFETY_ONLY + """

                             GROUP BY r.id),
                     tr AS (SELECT driver_id AS k, SUM(distance_km) AS km, COUNT(*) AS trips FROM dbo.trips
                            WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND start_time >= :from AND start_time < :to AND driver_id IS NOT NULL
                            GROUP BY driver_id)
                SELECT dr.id, dr.name, al.n, al.severe, al.penalty, tr.km, tr.trips
                FROM dbo.drivers dr LEFT JOIN al ON al.k = dr.id LEFT JOIN tr ON tr.k = dr.id
                WHERE (:tenantId = 0 OR dr.tenant_id = :tenantId) AND dr.deleted_at IS NULL
                """ + (single ? " AND dr.id = :driverId" : " AND dr.status = 'ACTIVE'");
    }

    /** Score formula, see the class comment. */
    public static BigDecimal score(int penalty, BigDecimal distanceKm) {
        BigDecimal km = distanceKm == null || distanceKm.compareTo(MIN_DISTANCE) < 0 ? MIN_DISTANCE : distanceKm;
        BigDecimal deduction = BigDecimal.valueOf(penalty).multiply(BigDecimal.valueOf(100)).divide(km, 1, RoundingMode.HALF_UP);
        BigDecimal s = BigDecimal.valueOf(100).subtract(deduction);
        return s.signum() < 0 ? BigDecimal.ZERO.setScale(1) : s.setScale(1, RoundingMode.HALF_UP);
    }

    public static String grade(BigDecimal score) {
        double s = score.doubleValue();
        return s >= 90 ? "A" : s >= 75 ? "B" : s >= 60 ? "C" : "D";
    }

    private static ScoreDto score(Map<String, Object> r) {
        int penalty = Rows.count(r, "penalty");
        BigDecimal km = Rows.decimal(r, "km");
        BigDecimal s = score(penalty, km);
        return new ScoreDto(Rows.id(r, "id"), Rows.str(r, "name"), Rows.count(r, "n"), Rows.count(r, "severe"), penalty,
                km == null ? BigDecimal.ZERO : km, Rows.count(r, "trips"), s, grade(s));
    }

    private static Ranked ranked(Map<String, Object> r) {
        return new Ranked(Rows.id(r, "k"), Rows.str(r, "name"), Rows.count(r, "n"), Rows.count(r, "penalty"));
    }

    private static MapSqlParameterSource params(long tenantId, TimeRanges.Range range) {
        return new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(range.from()), Types.TIMESTAMP).addValue("to", Times.utc(range.to()), Types.TIMESTAMP);
    }

    static String severityLabel(Short severity) {
        if (severity == null) {
            return null;
        }
        return switch (severity) {
            case 1 -> "Severe";
            case 2 -> "Moderate";
            case 3 -> "General";
            default -> "Notice";
        };
    }
}
