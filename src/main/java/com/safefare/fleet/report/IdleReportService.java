package com.safefare.fleet.report;

import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Idle and fuel waste report (BFF feature): idling time per vehicle from the recorded trips, with an estimated fuel
 * waste of idle hours x {@code idleLitresPerHour}. The fuel figure is an estimate; vehicles with fuel sensors report
 * actual levels through live monitoring.
 */
@Service
public class IdleReportService {

    public record IdleRow(long deviceId, String deviceName, String terminalNo, int tripCount, long drivingSeconds,
                          long idleSeconds, double idlePercent, BigDecimal distanceKm, BigDecimal estimatedIdleFuelLitres) {
    }

    public record IdleReport(Instant from, Instant to, double idleLitresPerHour, long totalIdleSeconds,
                             BigDecimal totalEstimatedIdleFuelLitres, List<IdleRow> vehicles) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    public IdleReportService(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Trips that started in [from, to) (default last 7 days, at most 92), vehicles with the most idling first. */
    @Transactional(readOnly = true)
    public IdleReport idle(long tenantId, Instant from, Instant to, List<Long> deviceIds, double idleLitresPerHour) {
        TimeRanges.Range range = TimeRanges.of(from, to, Duration.ofDays(7), Duration.ofDays(92));
        boolean filtered = deviceIds != null && !deviceIds.isEmpty();
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(range.from()), Types.TIMESTAMP).addValue("to", Times.utc(range.to()), Types.TIMESTAMP)
                .addValue("filtered", filtered ? 1 : 0).addValue("ids", filtered ? deviceIds : List.of(-1L));
        List<IdleRow> rows = jdbc.queryForList("""
                SELECT d.id AS device_id, d.name, d.terminal_no, COUNT(*) AS trips,
                       SUM(CAST(tr.driving_seconds AS bigint)) AS driving, SUM(CAST(tr.idle_seconds AS bigint)) AS idle,
                       SUM(tr.distance_km) AS distance
                FROM dbo.trips tr JOIN dbo.devices d ON d.id = tr.device_id
                WHERE (:tenantId = 0 OR tr.tenant_id = :tenantId) AND tr.start_time >= :from AND tr.start_time < :to
                  AND (:filtered = 0 OR tr.device_id IN (:ids))
                GROUP BY d.id, d.name, d.terminal_no
                ORDER BY SUM(CAST(tr.idle_seconds AS bigint)) DESC, d.name
                """, p).stream().map(r -> {
            long driving = Rows.lng(r, "driving") == null ? 0 : Rows.lng(r, "driving");
            long idle = Rows.lng(r, "idle") == null ? 0 : Rows.lng(r, "idle");
            double pct = driving + idle == 0 ? 0 : Math.round(idle * 1000.0 / (driving + idle)) / 10.0;
            return new IdleRow(Rows.id(r, "device_id"), Rows.str(r, "name"), Rows.str(r, "terminal_no"), Rows.count(r, "trips"),
                    driving, idle, pct, Rows.decimal(r, "distance"), litres(idle, idleLitresPerHour));
        }).toList();
        long totalIdle = rows.stream().mapToLong(IdleRow::idleSeconds).sum();
        return new IdleReport(range.from(), range.to(), idleLitresPerHour, totalIdle, litres(totalIdle, idleLitresPerHour), rows);
    }

    private static BigDecimal litres(long idleSeconds, double perHour) {
        return BigDecimal.valueOf(idleSeconds * perHour / 3600.0).setScale(2, RoundingMode.HALF_UP);
    }
}
