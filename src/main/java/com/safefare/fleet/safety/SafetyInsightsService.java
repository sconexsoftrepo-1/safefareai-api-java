package com.safefare.fleet.safety;

import com.safefare.fleet.alert.AlertSql;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Risky-locations heatmap and the false-positive feedback loop (BFF features). Both read the locally stored alarms;
 * the false-positive figures come from operators' alert outcomes (dismiss / resolve FALSE_POSITIVE).
 */
@Service
public class SafetyInsightsService {

    private static final Duration DEFAULT_RANGE = Duration.ofDays(30);
    private static final Duration MAX_RANGE = Duration.ofDays(366);
    private static final int MAX_CELLS = 2000;

    /** Grid cell centred at (lat, lon); {@code severeCount} counts severity 1-2. */
    public record HeatCell(double lat, double lon, int count, int severeCount) {
    }

    public record HeatmapDto(Instant from, Instant to, double cellDegrees, int alarmCount, boolean truncated,
                             List<HeatCell> cells) {
    }

    /** @param falsePositiveRate share of handled alarms closed as FALSE_POSITIVE, 0-1 (null when none handled) */
    public record FpRow(Long id, String name, String terminalNo, int total, int handled, int falsePositives,
                        Double falsePositiveRate) {
    }

    public record FalsePositiveDto(Instant from, Instant to, int total, int handled, int falsePositives,
                                   Double falsePositiveRate, List<FpRow> byAlarmType, List<FpRow> byDevice) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    public SafetyInsightsService(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Alarms with a position, counted per grid cell of {@code cellDegrees} (0.01 is about 1.1 km), densest first.
     * Optional bounding box (south, west, north, east) and minimum severity (1 = severe only).
     */
    @Transactional(readOnly = true)
    public HeatmapDto heatmap(long tenantId, Instant from, Instant to, double cellDegrees, List<Integer> alarmTypeIds,
                              Integer maxSeverity, Double south, Double west, Double north, Double east) {
        TimeRanges.Range range = TimeRanges.of(from, to, DEFAULT_RANGE, MAX_RANGE);
        boolean types = alarmTypeIds != null && !alarmTypeIds.isEmpty();
        MapSqlParameterSource p = params(tenantId, range).addValue("cell", cellDegrees)
                .addValue("types", types ? 1 : 0).addValue("typeIds", types ? alarmTypeIds : List.of(-1))
                .addValue("sev", maxSeverity, Types.SMALLINT)
                .addValue("south", south, Types.DOUBLE).addValue("west", west, Types.DOUBLE)
                .addValue("north", north, Types.DOUBLE).addValue("east", east, Types.DOUBLE)
                .addValue("limit", MAX_CELLS + 1);
        List<HeatCell> cells = jdbc.queryForList("""
                SELECT TOP (:limit) g.gy, g.gx, COUNT(*) AS n, SUM(CASE WHEN g.severity <= 2 THEN 1 ELSE 0 END) AS severe
                FROM (SELECT FLOOR(a.lat / :cell) AS gy, FLOOR(a.lon / :cell) AS gx, a.severity
                FROM dbo.alarms a
                WHERE (:tenantId = 0 OR a.tenant_id = :tenantId) AND a.alarm_time >= :from AND a.alarm_time < :to
                  AND a.lat IS NOT NULL AND a.lon IS NOT NULL AND NOT (a.lat = 0 AND a.lon = 0)
                  AND a.alarm_type_id NOT IN """ + AlertSql.NON_SAFETY_TYPES + """

                  AND (:types = 0 OR a.alarm_type_id IN (:typeIds)) AND (:sev IS NULL OR a.severity <= :sev)
                  AND (:south IS NULL OR a.lat >= :south) AND (:north IS NULL OR a.lat <= :north)
                  AND (:west IS NULL OR a.lon >= :west) AND (:east IS NULL OR a.lon <= :east)
                ) g
                GROUP BY g.gy, g.gx
                ORDER BY COUNT(*) DESC
                """, p).stream().map(r -> new HeatCell(
                round((Rows.dbl(r, "gy") + 0.5) * cellDegrees), round((Rows.dbl(r, "gx") + 0.5) * cellDegrees),
                Rows.count(r, "n"), Rows.count(r, "severe"))).toList();
        boolean truncated = cells.size() > MAX_CELLS;
        List<HeatCell> shown = truncated ? cells.subList(0, MAX_CELLS) : cells;
        return new HeatmapDto(range.from(), range.to(), cellDegrees, shown.stream().mapToInt(HeatCell::count).sum(),
                truncated, shown);
    }

    /** False-positive rates per alarm type and per device (top 50 each), noisiest first. */
    @Transactional(readOnly = true)
    public FalsePositiveDto falsePositives(long tenantId, Instant from, Instant to) {
        TimeRanges.Range range = TimeRanges.of(from, to, DEFAULT_RANGE, MAX_RANGE);
        MapSqlParameterSource p = params(tenantId, range);
        String counts = """
                COUNT(*) AS total,
                SUM(CASE WHEN a.handling_status IN ('RESOLVED','DISMISSED') THEN 1 ELSE 0 END) AS handled,
                SUM(CASE WHEN a.handling_outcome = 'FALSE_POSITIVE' THEN 1 ELSE 0 END) AS fp
                """;
        String where = " WHERE (:tenantId = 0 OR a.tenant_id = :tenantId) AND a.alarm_time >= :from AND a.alarm_time < :to"
                + AlertSql.SAFETY_ONLY + " ";
        var totals = jdbc.queryForMap("SELECT " + counts + " FROM dbo.alarms a" + where, p);
        List<FpRow> byType = jdbc.queryForList("SELECT TOP 50 t.id, t.label AS name, NULL AS terminal_no, " + counts
                + " FROM dbo.alarms a JOIN dbo.alarm_types t ON t.id = a.alarm_type_id" + where
                + " GROUP BY t.id, t.label ORDER BY SUM(CASE WHEN a.handling_outcome = 'FALSE_POSITIVE' THEN 1 ELSE 0 END) DESC, COUNT(*) DESC", p)
                .stream().map(SafetyInsightsService::fp).toList();
        List<FpRow> byDevice = jdbc.queryForList("SELECT TOP 50 d.id, d.name, d.terminal_no, " + counts
                + " FROM dbo.alarms a JOIN dbo.devices d ON d.id = a.device_id" + where
                + " GROUP BY d.id, d.name, d.terminal_no ORDER BY SUM(CASE WHEN a.handling_outcome = 'FALSE_POSITIVE' THEN 1 ELSE 0 END) DESC, COUNT(*) DESC", p)
                .stream().map(SafetyInsightsService::fp).toList();
        int handled = Rows.count(totals, "handled");
        int fp = Rows.count(totals, "fp");
        return new FalsePositiveDto(range.from(), range.to(), Rows.count(totals, "total"), handled, fp, rate(fp, handled),
                byType, byDevice);
    }

    private static MapSqlParameterSource params(long tenantId, TimeRanges.Range range) {
        return new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(range.from()), Types.TIMESTAMP).addValue("to", Times.utc(range.to()), Types.TIMESTAMP);
    }

    private static FpRow fp(java.util.Map<String, Object> r) {
        int handled = Rows.count(r, "handled");
        int fp = Rows.count(r, "fp");
        return new FpRow(Rows.lng(r, "id"), Rows.str(r, "name"), Rows.str(r, "terminal_no"), Rows.count(r, "total"),
                handled, fp, rate(fp, handled));
    }

    private static Double rate(int fp, int handled) {
        return handled == 0 ? null : Math.round(fp * 1000.0 / handled) / 1000.0;
    }

    private static double round(double v) {
        return Math.round(v * 1_000_000d) / 1_000_000d;
    }
}
