package com.safefare.fleet.trip;

import com.safefare.fleet.alert.AlertRepository;
import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.driver.DriverRepository;
import com.safefare.fleet.monitor.TelemetryRepository;
import com.safefare.fleet.monitor.TelemetryRepository.PositionRow;
import com.safefare.fleet.security.AuthPrincipal;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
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
import java.util.List;
import java.util.Map;

/**
 * Trip History and Trip List, Trip Route and Playback, Trip Distance and Duration. Trips are the recorded journeys in
 * dbo.trips (with dbo.trip_stops); the route comes from stored positions (dbo.device_positions, written by live
 * monitoring and track queries). An open trip (no end time) is in progress.
 */
@Service
public class TripService {

    private static final Duration DEFAULT_RANGE = Duration.ofDays(7);
    private static final Duration MAX_RANGE = Duration.ofDays(92);
    private static final int MAX_ROUTE_POINTS = 5000;

    public record TripDto(long id, long deviceId, String deviceName, String terminalNo, Long driverId, String driverName,
                          Instant startTime, Instant endTime, boolean inProgress, Double startLat, Double startLon,
                          Double endLat, Double endLon, BigDecimal distanceKm, long durationSeconds, int drivingSeconds,
                          int idleSeconds, Float maxSpeedKmh, Float avgSpeedKmh, int stopCount, int alarmCount) {
    }

    public record StopDto(long id, String stopType, Instant startTime, Instant endTime, Double lat, Double lon,
                          String address) {
    }

    public record TripDetailDto(TripDto trip, List<StopDto> stops) {
    }

    public record RoutePointDto(Instant deviceTime, double lat, double lon, Float speedKmh, Short directionDeg,
                                BigDecimal mileageKm) {
    }

    public record RouteDto(TripDto trip, List<RoutePointDto> points, boolean truncated, List<StopDto> stops,
                           List<AlertRow> events) {
    }

    public record DaySummary(LocalDate day, int tripCount, BigDecimal distanceKm, long drivingSeconds) {
    }

    public record SummaryDto(Instant from, Instant to, int tripCount, int inProgressCount, BigDecimal totalDistanceKm,
                             long totalDurationSeconds, long totalDrivingSeconds, long totalIdleSeconds,
                             BigDecimal avgDistanceKm, long avgDurationSeconds, Float maxSpeedKmh, int alarmCount,
                             List<DaySummary> days) {
    }

    /** Manual trip; omit endTime for a trip still in progress. Times are ISO-8601 UTC. */
    public record TripRequest(@NotNull Long deviceId, Long driverId, @NotNull Instant startTime, Instant endTime,
                              @DecimalMin("-90") @DecimalMax("90") Double startLat,
                              @DecimalMin("-180") @DecimalMax("180") Double startLon,
                              @DecimalMin("-90") @DecimalMax("90") Double endLat,
                              @DecimalMin("-180") @DecimalMax("180") Double endLon,
                              @PositiveOrZero @Digits(integer = 7, fraction = 3) BigDecimal distanceKm,
                              @PositiveOrZero Integer drivingSeconds, @PositiveOrZero Integer idleSeconds,
                              @PositiveOrZero @Max(500) Float maxSpeedKmh, @PositiveOrZero @Max(500) Float avgSpeedKmh) {
    }

    private static final String SELECT = """
            SELECT tr.id, tr.device_id, d.name AS device_name, d.terminal_no, tr.driver_id, r.name AS driver_name,
                   tr.start_time, tr.end_time, tr.start_lat, tr.start_lon, tr.end_lat, tr.end_lon, tr.distance_km,
                   tr.driving_seconds, tr.idle_seconds, tr.max_speed_kmh, tr.avg_speed_kmh, tr.stop_count, tr.alarm_count
            FROM dbo.trips tr
            JOIN dbo.devices d ON d.id = tr.device_id
            LEFT JOIN dbo.drivers r ON r.id = tr.driver_id
            """;

    private static final String FILTER = """
             WHERE (:tenantId = 0 OR tr.tenant_id = :tenantId) AND tr.start_time >= :from AND tr.start_time < :to
               AND (:deviceId IS NULL OR tr.device_id = :deviceId) AND (:driverId IS NULL OR tr.driver_id = :driverId)
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final TelemetryRepository telemetry;
    private final AlertRepository alerts;
    private final DeviceRepository devices;
    private final DriverRepository drivers;
    private final AuditService audit;

    public TripService(NamedParameterJdbcTemplate jdbc, TelemetryRepository telemetry, AlertRepository alerts,
                       DeviceRepository devices, DriverRepository drivers, AuditService audit) {
        this.jdbc = jdbc;
        this.telemetry = telemetry;
        this.alerts = alerts;
        this.devices = devices;
        this.drivers = drivers;
        this.audit = audit;
    }

    /** Trips that started in [from, to) (default last 7 days, at most 92), newest first. */
    @Transactional(readOnly = true)
    public Page<TripDto> list(long tenantId, Instant from, Instant to, Long deviceId, Long driverId, int pageNumber, int pageSize) {
        MapSqlParameterSource p = filter(tenantId, TimeRanges.of(from, to, DEFAULT_RANGE, MAX_RANGE), deviceId, driverId)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.trips tr" + FILTER, p, Long.class);
        List<TripDto> rows = jdbc.queryForList(SELECT + FILTER
                + " ORDER BY tr.start_time DESC, tr.id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(TripService::trip).toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    @Transactional(readOnly = true)
    public TripDetailDto get(long tenantId, long id) {
        TripDto trip = load(tenantId, id);
        return new TripDetailDto(trip, stops(tenantId, id));
    }

    /** Stored route points between trip start and end (or now while in progress), with stops and safety events. */
    @Transactional(readOnly = true)
    public RouteDto route(long tenantId, long id) {
        TripDto trip = load(tenantId, id);
        Instant end = trip.endTime() == null ? Times.now() : trip.endTime();
        List<PositionRow> rows = telemetry.positions(tenantId, trip.deviceId(), trip.startTime(), end, MAX_ROUTE_POINTS + 1);
        boolean truncated = rows.size() > MAX_ROUTE_POINTS;
        List<RoutePointDto> points = rows.stream().limit(MAX_ROUTE_POINTS)
                .map(r -> new RoutePointDto(r.deviceTime(), r.lat(), r.lon(), r.speedKmh(), r.directionDeg(), r.mileageKm()))
                .toList();
        return new RouteDto(trip, points, truncated, stops(tenantId, id),
                alerts.forDevice(tenantId, trip.deviceId(), trip.startTime(), end.plusMillis(1), 500));
    }

    /** Totals and per-day breakdown for trips that started in [from, to). */
    @Transactional(readOnly = true)
    public SummaryDto summary(long tenantId, Instant from, Instant to, Long deviceId, Long driverId) {
        TimeRanges.Range range = TimeRanges.of(from, to, DEFAULT_RANGE, MAX_RANGE);
        MapSqlParameterSource p = filter(tenantId, range, deviceId, driverId).addValue("now", Times.utc(Times.now()), Types.TIMESTAMP);
        Map<String, Object> t = jdbc.queryForMap("""
                SELECT COUNT(*) AS trips, SUM(CASE WHEN tr.end_time IS NULL THEN 1 ELSE 0 END) AS open_trips,
                       COALESCE(SUM(tr.distance_km), 0) AS distance,
                       COALESCE(SUM(CAST(DATEDIFF(SECOND, tr.start_time, COALESCE(tr.end_time, :now)) AS bigint)), 0) AS duration,
                       COALESCE(SUM(CAST(tr.driving_seconds AS bigint)), 0) AS driving,
                       COALESCE(SUM(CAST(tr.idle_seconds AS bigint)), 0) AS idle,
                       MAX(tr.max_speed_kmh) AS max_speed, COALESCE(SUM(CAST(tr.alarm_count AS int)), 0) AS alarms
                FROM dbo.trips tr""" + FILTER, p);
        List<DaySummary> days = jdbc.queryForList("""
                SELECT CAST(tr.start_time AS date) AS day, COUNT(*) AS trips, COALESCE(SUM(tr.distance_km), 0) AS distance,
                       COALESCE(SUM(CAST(tr.driving_seconds AS bigint)), 0) AS driving
                FROM dbo.trips tr""" + FILTER + " GROUP BY CAST(tr.start_time AS date) ORDER BY day", p)
                .stream().map(r -> new DaySummary(Rows.date(r, "day"), Rows.count(r, "trips"), Rows.decimal(r, "distance"),
                        Rows.lng(r, "driving"))).toList();
        int count = Rows.count(t, "trips");
        BigDecimal distance = Rows.decimal(t, "distance");
        long duration = Rows.lng(t, "duration");
        return new SummaryDto(range.from(), range.to(), count, Rows.count(t, "open_trips"), distance, duration,
                Rows.lng(t, "driving"), Rows.lng(t, "idle"),
                count == 0 ? BigDecimal.ZERO : distance.divide(BigDecimal.valueOf(count), 3, RoundingMode.HALF_UP),
                count == 0 ? 0 : duration / count, Rows.flt(t, "max_speed"), Rows.count(t, "alarms"), days);
    }

    // ---- manual create / edit / delete ----------------------------------------------------------------

    /**
     * Creates a trip for a device of the tenant (e.g. a journey recorded outside the tracker). Duplicate
     * (device, start time) is rejected with 409 DUPLICATE.
     */
    @Transactional
    public TripDetailDto create(AuthPrincipal actor, TripRequest req) {
        long tenantId = actor.tenantId();
        validate(tenantId, req);
        Long id = jdbc.queryForObject("""
                INSERT INTO dbo.trips (tenant_id, device_id, driver_id, start_time, end_time, start_lat, start_lon, end_lat,
                                       end_lon, distance_km, driving_seconds, idle_seconds, max_speed_kmh, avg_speed_kmh)
                OUTPUT inserted.id
                VALUES (:tenantId, :deviceId, :driverId, :startTime, :endTime, :startLat, :startLon, :endLat, :endLon,
                        :distanceKm, :drivingSeconds, :idleSeconds, :maxSpeedKmh, :avgSpeedKmh)
                """, values(tenantId, req), Long.class);
        audit.record(tenantId, actor.userId(), "TRIP_CREATE", "TRIP", id, null,
                Map.of("deviceId", req.deviceId(), "startTime", req.startTime().toString()));
        return get(tenantId, id);
    }

    /** Replaces every editable field. Stops and alarm counts are kept. */
    @Transactional
    public TripDetailDto update(AuthPrincipal actor, long id, TripRequest req) {
        long tenantId = actor.tenantId();
        TripDto before = load(tenantId, id);
        validate(tenantId, req);
        jdbc.update("""
                UPDATE dbo.trips SET device_id = :deviceId, driver_id = :driverId, start_time = :startTime, end_time = :endTime,
                       start_lat = :startLat, start_lon = :startLon, end_lat = :endLat, end_lon = :endLon,
                       distance_km = :distanceKm, driving_seconds = :drivingSeconds, idle_seconds = :idleSeconds,
                       max_speed_kmh = :maxSpeedKmh, avg_speed_kmh = :avgSpeedKmh
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id
                """, values(tenantId, req).addValue("id", id, Types.BIGINT));
        audit.record(tenantId, actor.userId(), "TRIP_UPDATE", "TRIP", id,
                Map.of("deviceId", before.deviceId(), "startTime", before.startTime().toString()),
                Map.of("deviceId", req.deviceId(), "startTime", req.startTime().toString()));
        return get(tenantId, id);
    }

    /** Deletes the trip and its stops. Stored positions and alerts are not affected. */
    @Transactional
    public void delete(AuthPrincipal actor, long id) {
        long tenantId = actor.tenantId();
        TripDto before = load(tenantId, id);
        jdbc.update("DELETE FROM dbo.trips WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id", Map.of("tenantId", tenantId, "id", id));
        audit.record(tenantId, actor.userId(), "TRIP_DELETE", "TRIP", id,
                Map.of("deviceId", before.deviceId(), "startTime", before.startTime().toString()), null);
    }

    private void validate(long tenantId, TripRequest req) {
        if (req.endTime() != null && req.endTime().isBefore(req.startTime())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "endTime must not be before startTime");
        }
        if (req.startTime().isAfter(Times.now())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "startTime must not be in the future");
        }
        devices.findActive(tenantId, req.deviceId())
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_REFERENCE, "deviceId does not exist"));
        if (req.driverId() != null) {
            drivers.findActive(tenantId, req.driverId())
                    .orElseThrow(() -> new ApiException(ErrorCode.INVALID_REFERENCE, "driverId does not exist"));
        }
    }

    private static MapSqlParameterSource values(long tenantId, TripRequest req) {
        return new MapSqlParameterSource("tenantId", tenantId)
                .addValue("deviceId", req.deviceId(), Types.BIGINT).addValue("driverId", req.driverId(), Types.BIGINT)
                .addValue("startTime", Times.utc(Times.millis(req.startTime())), Types.TIMESTAMP)
                .addValue("endTime", req.endTime() == null ? null : Times.utc(Times.millis(req.endTime())), Types.TIMESTAMP)
                .addValue("startLat", req.startLat(), Types.DOUBLE).addValue("startLon", req.startLon(), Types.DOUBLE)
                .addValue("endLat", req.endLat(), Types.DOUBLE).addValue("endLon", req.endLon(), Types.DOUBLE)
                .addValue("distanceKm", req.distanceKm() == null ? BigDecimal.ZERO : req.distanceKm(), Types.DECIMAL)
                .addValue("drivingSeconds", req.drivingSeconds() == null ? 0 : req.drivingSeconds(), Types.INTEGER)
                .addValue("idleSeconds", req.idleSeconds() == null ? 0 : req.idleSeconds(), Types.INTEGER)
                .addValue("maxSpeedKmh", req.maxSpeedKmh(), Types.REAL).addValue("avgSpeedKmh", req.avgSpeedKmh(), Types.REAL);
    }

    private TripDto load(long tenantId, long id) {
        return jdbc.queryForList(SELECT + " WHERE (:tenantId = 0 OR tr.tenant_id = :tenantId) AND tr.id = :id", Map.of("tenantId", tenantId, "id", id))
                .stream().map(TripService::trip).findFirst().orElseThrow(() -> ApiException.notFound("Trip"));
    }

    private List<StopDto> stops(long tenantId, long tripId) {
        return jdbc.queryForList("""
                SELECT id, stop_type, start_time, end_time, lat, lon, address FROM dbo.trip_stops
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND trip_id = :id ORDER BY start_time
                """, Map.of("tenantId", tenantId, "id", tripId)).stream().map(r -> new StopDto(Rows.id(r, "id"),
                Rows.str(r, "stop_type"), Rows.instant(r, "start_time"), Rows.instant(r, "end_time"), Rows.dbl(r, "lat"),
                Rows.dbl(r, "lon"), Rows.str(r, "address"))).toList();
    }

    private static MapSqlParameterSource filter(long tenantId, TimeRanges.Range range, Long deviceId, Long driverId) {
        return new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(range.from()), Types.TIMESTAMP).addValue("to", Times.utc(range.to()), Types.TIMESTAMP)
                .addValue("deviceId", deviceId, Types.BIGINT).addValue("driverId", driverId, Types.BIGINT);
    }

    static TripDto trip(Map<String, Object> r) {
        Instant start = Rows.instant(r, "start_time");
        Instant end = Rows.instant(r, "end_time");
        long duration = Duration.between(start, end == null ? Times.now() : end).getSeconds();
        return new TripDto(Rows.id(r, "id"), Rows.id(r, "device_id"), Rows.str(r, "device_name"), Rows.str(r, "terminal_no"),
                Rows.lng(r, "driver_id"), Rows.str(r, "driver_name"), start, end, end == null, Rows.dbl(r, "start_lat"),
                Rows.dbl(r, "start_lon"), Rows.dbl(r, "end_lat"), Rows.dbl(r, "end_lon"), Rows.decimal(r, "distance_km"),
                duration, Rows.count(r, "driving_seconds"), Rows.count(r, "idle_seconds"), Rows.flt(r, "max_speed_kmh"),
                Rows.flt(r, "avg_speed_kmh"), Rows.count(r, "stop_count"), Rows.count(r, "alarm_count"));
    }
}
