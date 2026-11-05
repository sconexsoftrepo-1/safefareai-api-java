package com.safefare.fleet.geofence;

import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Geofence Entry and Exit Alerts: event history from dbo.geofence_events (ENTER, EXIT, OVERSPEED, OFFSET, INCOMPLETE). */
@Service
public class GeofenceEventService {

    private static final Set<String> TYPES = Set.of("ENTER", "EXIT", "OVERSPEED", "OFFSET", "INCOMPLETE");

    public record GeofenceEventDto(long id, long geofenceId, String geofenceName, long deviceId, String deviceName,
                                   String terminalNo, String eventType, Instant eventTime, Double lat, Double lon,
                                   Float speedKmh, Integer durationSec) {
    }

    public record EventSummary(Instant from, Instant to, Map<String, Integer> byType) {
    }

    private static final String FROM = """
             FROM dbo.geofence_events e
             JOIN dbo.geofences g ON g.id = e.geofence_id
             JOIN dbo.devices d ON d.id = e.device_id
             WHERE (:tenantId = 0 OR e.tenant_id = :tenantId) AND e.event_time >= :from AND e.event_time < :to
               AND (:geofenceId IS NULL OR e.geofence_id = :geofenceId) AND (:deviceId IS NULL OR e.device_id = :deviceId)
               AND (:type IS NULL OR e.event_type = :type)
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public GeofenceEventService(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Default last 7 days, at most 92 days; newest first. */
    @Transactional(readOnly = true)
    public Page<GeofenceEventDto> search(long tenantId, Instant from, Instant to, Long geofenceId, Long deviceId,
                                         String eventType, int pageNumber, int pageSize) {
        MapSqlParameterSource p = params(tenantId, range(from, to), geofenceId, deviceId, eventType)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + FROM, p, Long.class);
        List<GeofenceEventDto> rows = jdbc.queryForList("""
                SELECT e.id, e.geofence_id, g.name AS geofence_name, e.device_id, d.name AS device_name, d.terminal_no,
                       e.event_type, e.event_time, e.lat, e.lon, e.speed_kmh, e.duration_sec
                """ + FROM + " ORDER BY e.event_time DESC, e.id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(r -> new GeofenceEventDto(Rows.id(r, "id"), Rows.id(r, "geofence_id"),
                        Rows.str(r, "geofence_name"), Rows.id(r, "device_id"), Rows.str(r, "device_name"),
                        Rows.str(r, "terminal_no"), Rows.str(r, "event_type"), Rows.instant(r, "event_time"),
                        Rows.dbl(r, "lat"), Rows.dbl(r, "lon"), Rows.flt(r, "speed_kmh"), Rows.integer(r, "duration_sec")))
                .toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    /** Event counts per type for the same filters. */
    @Transactional(readOnly = true)
    public EventSummary summary(long tenantId, Instant from, Instant to, Long geofenceId, Long deviceId) {
        TimeRanges.Range range = range(from, to);
        MapSqlParameterSource p = params(tenantId, range, geofenceId, deviceId, null);
        Map<String, Integer> byType = new TreeMap<>();
        TYPES.forEach(t -> byType.put(t, 0));
        jdbc.queryForList("SELECT e.event_type, COUNT(*) AS n" + FROM + " GROUP BY e.event_type", p)
                .forEach(r -> byType.put(Rows.str(r, "event_type"), Rows.count(r, "n")));
        return new EventSummary(range.from(), range.to(), byType);
    }

    private static TimeRanges.Range range(Instant from, Instant to) {
        return TimeRanges.of(from, to, Duration.ofDays(7), Duration.ofDays(92));
    }

    private static MapSqlParameterSource params(long tenantId, TimeRanges.Range range, Long geofenceId, Long deviceId,
                                                String eventType) {
        if (eventType != null && !TYPES.contains(eventType)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "eventType must be one of " + String.join(", ", TYPES));
        }
        return new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(range.from()), Types.TIMESTAMP).addValue("to", Times.utc(range.to()), Types.TIMESTAMP)
                .addValue("geofenceId", geofenceId, Types.BIGINT).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("type", eventType, Types.VARCHAR);
    }
}
