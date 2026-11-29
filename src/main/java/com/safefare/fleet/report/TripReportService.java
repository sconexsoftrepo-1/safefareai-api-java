package com.safefare.fleet.report;

import com.safefare.fleet.alert.AlertRepository;
import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.alert.AlertRepository.EvidenceRow;
import com.safefare.fleet.alert.AlertSql;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.driver.DriverRepository;
import com.safefare.fleet.driver.DriverService;
import com.safefare.fleet.driver.DriverService.DriverDto;
import com.safefare.fleet.geofence.GeofenceEventService;
import com.safefare.fleet.geofence.GeofenceEventService.GeofenceEventDto;
import com.safefare.fleet.monitor.TelemetryRepository;
import com.safefare.fleet.monitor.TelemetryRepository.PositionRow;
import com.safefare.fleet.safety.SafetyService;
import com.safefare.fleet.sensor.AlcoholDtos.DetectionStatus;
import com.safefare.fleet.sensor.AlcoholReadingRepository;
import com.safefare.fleet.trip.TripService.StopDto;
import com.safefare.fleet.vendor.MediaUrls;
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
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Trip-wise report.
 * <ul>
 *   <li>{@link #list}: one row per trip with driver, vehicle, origin / destination, distance, odometer, durations,
 *       speeds, alert / alarm / geofence counts and safety score, filtered by driver, vehicle, group, status,
 *       distance, alert presence, severity, alarm type and keyword, plus totals of every matching trip.</li>
 *   <li>{@link #detail}: everything about one trip - trip details, vehicle, driver, dispatch, locations (start / end,
 *       stops, route), mileage (recorded, odometer, GPS, vendor daily), speed analysis with overspeed episodes,
 *       safety score, AI alerts, routine alarms, platform alerts, geofence events, bus stop visits and passenger
 *       counts, alcohol checks, the pre-trip checklist, media and video files, and one chronological timeline.</li>
 * </ul>
 * Local data only. A trip without {@code driver_id} is attributed to the driver assigned to the vehicle at the trip
 * start (dbo.device_driver_assignments). An alarm belongs to a trip when it was raised on the trip's device between
 * the trip start and end (now while in progress). "Alerts" are AI alarms (video / ADAS / DSM / BSD), "alarms" are
 * routine ones (category 3), "platform alerts" are non-safety alarms raised by the platform (passenger mismatch); the
 * safety score ignores platform alerts (see {@link SafetyService}).
 */
@Service
public class TripReportService {

    static final Duration DEFAULT_RANGE = Duration.ofDays(7);
    static final Duration MAX_RANGE = Duration.ofDays(31);
    static final int MAX_ANALYSED_POINTS = 20_000;
    static final int MAX_ALARMS = 2000;
    static final int MAX_GEOFENCE_EVENTS = 500;
    static final int MAX_MEDIA = 200;
    /** A checklist submitted up to this long before the trip start counts as the pre-trip checklist. */
    static final Duration CHECKLIST_LOOKBACK = Duration.ofHours(12);
    /** Gaps between route points longer than this are not counted in speed bands / overspeed time. */
    static final Duration MAX_POINT_GAP = Duration.ofMinutes(5);

    private static final Map<String, String> SORTS = Map.of(
            "startTime", "start_time", "distanceKm", "distance_km", "durationSeconds", "duration_seconds",
            "alertCount", "safety_count", "maxSpeedKmh", "max_speed_kmh", "penaltyPoints", "penalty");

    // ---- list: request / response -----------------------------------------------------------------------

    /**
     * Filters of the trip list. Times are ISO-8601 UTC; trips that started in [from, to) (default last 7 days, at most
     * 31). status: COMPLETED or IN_PROGRESS. hasAlerts: only trips with (true) / without (false) safety alarms.
     * maxSeverity: only trips with at least one safety alarm of this severity or worse (1 severe .. 4 notice).
     * alarmTypeIds: only trips with at least one alarm of these types. sort: field[,asc|desc], field one of startTime,
     * distanceKm, durationSeconds, alertCount, maxSpeedKmh, penaltyPoints (default startTime,desc).
     */
    public record TripFilter(Instant from, Instant to, Long driverId, List<Long> deviceIds, Long vehicleId,
                             Long groupId, String status, BigDecimal minDistanceKm, BigDecimal maxDistanceKm,
                             Boolean hasAlerts, Short maxSeverity, List<Integer> alarmTypeIds, String keyword,
                             String sort, int pageNumber, int pageSize) {
    }

    public record TripRow(long tripId, long deviceId, String deviceName, String terminalNo, Long vehicleId,
                          String vehicleNumber, Long groupId, String groupName, Long driverId, String driverName,
                          String driverPhone, String driverAttribution, Instant startTime, Instant endTime,
                          boolean inProgress, long durationSeconds, int drivingSeconds, int idleSeconds,
                          double idlePercent, Place from, Place to, BigDecimal distanceKm, BigDecimal odometerStartKm,
                          BigDecimal odometerEndKm, BigDecimal odometerDistanceKm, Float maxSpeedKmh, Float avgSpeedKmh,
                          int stopCount, int alertCount, int alarmCount, int platformAlertCount, int severeCount,
                          int openCount, int geofenceEventCount, int penaltyPoints, BigDecimal safetyScore,
                          String grade, BigDecimal estimatedIdleFuelLitres, Long dispatchId, String dispatchTitle) {
    }

    public record TripTotals(int tripCount, int completedTrips, int inProgressTrips, int driverCount,
                             int vehicleCount, BigDecimal totalDistanceKm, long totalDurationSeconds,
                             long drivingSeconds, long idleSeconds, double idlePercent, BigDecimal avgDistanceKm,
                             long avgDurationSeconds, Float maxSpeedKmh, int alertCount, int alarmCount,
                             int platformAlertCount, int severeCount, int openCount, int geofenceEventCount,
                             int tripsWithAlerts, BigDecimal estimatedIdleFuelLitres, BigDecimal safetyScore,
                             String grade) {
    }

    public record TripListDto(Instant generatedAt, Instant from, Instant to, TripFilter filter, TripTotals totals,
                              int pageNumber, int pageSize, long total, List<TripRow> trips) {
    }

    // ---- detail: response -------------------------------------------------------------------------------

    public record Options(int maxRoutePoints, double speedLimitKmh, double idleLitresPerHour, boolean includeRoute,
                          boolean includeEvidence) {
    }

    /** {@code label} is the dispatch origin / destination text when the trip matches a dispatch. */
    public record Place(Double lat, Double lon, String label) {
    }

    public record TripInfo(long tripId, Instant startTime, Instant endTime, boolean inProgress, String status,
                           long durationSeconds, int drivingSeconds, int idleSeconds, double idlePercent,
                           int stopCount, int parkingCount, int idlingCount, long parkingSeconds, long idlingStopSeconds,
                           Instant createdAt) {
    }

    public record VehicleSection(long deviceId, String deviceName, String terminalNo, String simNumber,
                                 String plateColor, Long groupId, String groupName, String deviceModel,
                                 short cameraCount, Long vehicleId, String vehicleNumber, String vehicleType,
                                 String make, String model, Short yearOfManufacture, String color,
                                 Short passengerCapacity, Instant insuranceDueAt, Instant maintenanceDueAt,
                                 Instant serviceExpiresAt) {
    }

    /** Driver data stored on the device at the vendor (may differ from the driver profile). */
    public record VendorDriver(String name, String phone, String drivingLicense, String card) {
    }

    public record ShiftInfo(long id, Instant startedAt, Instant endedAt, BigDecimal startOdometerKm,
                            BigDecimal endOdometerKm, String note) {
    }

    /** attribution: TRIP (driver recorded on the trip), ASSIGNMENT (vehicle assignment at trip start) or NONE. */
    public record DriverSection(Long driverId, String name, String attribution, DriverDto profile,
                                VendorDriver vendorDriver, ShiftInfo shift) {
    }

    public record TripDispatch(long id, String title, String origin, String destination, String status,
                               Instant scheduledStart, Instant scheduledEnd, Instant startedAt, Instant completedAt,
                               Long startDelaySeconds) {
    }

    public record RoutePoint(Instant time, double lat, double lon, Float speedKmh, Short directionDeg,
                             BigDecimal mileageKm, Short runState) {
    }

    public record LocationSection(Place start, Place end, List<StopDto> stops, int pointCount, int returnedPoints,
                                  boolean pointsTruncated, Bounds bounds, List<RoutePoint> route) {
    }

    public record Bounds(double minLat, double minLon, double maxLat, double maxLon) {
    }

    public record VendorMileage(LocalDate periodStart, LocalDate periodEnd, BigDecimal distanceKm,
                                BigDecimal startMileageKm, BigDecimal endMileageKm) {
    }

    /**
     * recordedDistanceKm: dbo.trips.distance_km. odometerDistanceKm: last minus first odometer reading in the trip.
     * gpsDistanceKm: sum of distances between stored route points. vendorDaily: vendor mileage of the trip day(s).
     */
    public record MileageSection(BigDecimal recordedDistanceKm, BigDecimal odometerStartKm, BigDecimal odometerEndKm,
                                 BigDecimal odometerDistanceKm, BigDecimal gpsDistanceKm,
                                 BigDecimal currentOdometerKm, BigDecimal estimatedIdleFuelLitres,
                                 Double kmPerDrivingHour, List<VendorMileage> vendorDaily) {
    }

    public record SpeedBand(String band, long seconds, double percent) {
    }

    public record OverspeedEpisode(Instant start, Instant end, long durationSeconds, float maxSpeedKmh,
                                   Double lat, Double lon) {
    }

    public record SpeedSection(Float maxSpeedKmh, Float avgSpeedKmh, Double avgMovingSpeedKmh, double speedLimitKmh,
                               int overspeedCount, long overspeedSeconds, List<OverspeedEpisode> overspeeds,
                               List<SpeedBand> bands) {
    }

    public record Count(String key, String label, int count) {
    }

    public record SafetySection(int safetyEvents, int severe, int penaltyPoints, Double eventsPer100Km,
                                BigDecimal score, String grade, String rating) {
    }

    public record AlertItem(AlertRow alert, List<EvidenceRow> evidence) {
    }

    public record AlertSection(int total, int open, int resolved, int dismissed, int falsePositives, int severe,
                               List<Count> bySeverity, List<Count> byType, boolean truncated, List<AlertItem> items) {
    }

    public record GeofenceSection(int total, Map<String, Integer> byType, boolean truncated,
                                  List<GeofenceEventDto> events) {
    }

    public record StopVisit(long stopId, String stopName, BigDecimal lat, BigDecimal lon, Instant visitTime,
                            Integer sensorCount, Integer boarded, Integer alighted, Integer actualCount) {
    }

    public record PassengerAlert(long id, String alertType, String stopName, Instant stopVisitTime, int busCapacity,
                                 Integer actualCount, Integer sensorCount, Integer difference, Integer overCapacityBy) {
    }

    public record PassengerSection(Short busCapacity, int stopVisits, Integer maxOnboard, Integer totalBoarded,
                                   Integer totalAlighted, List<StopVisit> visits, List<PassengerAlert> alerts) {
    }

    public record AlcoholCheck(String sensorId, Instant time, String rawValue, DetectionStatus status) {
    }

    public record Checklist(long id, Long driverId, Instant submittedAt, boolean allPassed, int failedCount,
                            String note, String items) {
    }

    public record MediaItem(long id, Short channel, String mediaType, Integer triggerType, Instant capturedAt,
                            Double lat, Double lon, Instant startTime, Instant endTime, String filePath,
                            String previewUrl) {
    }

    public record VideoFile(long id, short channel, Instant beginTime, Instant endTime, short dataType,
                            short streamType, BigDecimal fileSizeMb) {
    }

    /**
     * type: TRIP_START, TRIP_END, STOP_START, STOP_END, ALERT, ALARM, PLATFORM_ALERT, GEOFENCE, OVERSPEED,
     * BUS_STOP, PASSENGER_ALERT, ALCOHOL_TEST, CHECKLIST, MEDIA. severity is set for alarms (1 severe .. 4 notice).
     */
    public record TimelineEvent(Instant time, String type, String title, String detail, Short severity, Double lat,
                                Double lon, Long refId) {
    }

    public record TripReportDto(Instant generatedAt, Options options, TripInfo trip, VehicleSection vehicle,
                                DriverSection driver, TripDispatch dispatch, LocationSection locations,
                                MileageSection mileage, SpeedSection speed, SafetySection safety, AlertSection alerts,
                                AlertSection alarms, AlertSection platformAlerts, GeofenceSection geofences,
                                PassengerSection passengers, List<AlcoholCheck> alcoholChecks, Checklist checklist,
                                List<MediaItem> media, List<VideoFile> videoFiles, List<TimelineEvent> timeline) {
    }

    // -----------------------------------------------------------------------------------------------------

    private final NamedParameterJdbcTemplate jdbc;
    private final AlertRepository alertRepo;
    private final DriverRepository driverRepo;
    private final DriverService driverService;
    private final GeofenceEventService geofenceEvents;
    private final TelemetryRepository telemetry;
    private final MediaUrls urls;

    public TripReportService(NamedParameterJdbcTemplate jdbc, AlertRepository alertRepo, DriverRepository driverRepo,
                             DriverService driverService, GeofenceEventService geofenceEvents,
                             TelemetryRepository telemetry, MediaUrls urls) {
        this.jdbc = jdbc;
        this.alertRepo = alertRepo;
        this.driverRepo = driverRepo;
        this.driverService = driverService;
        this.geofenceEvents = geofenceEvents;
        this.telemetry = telemetry;
        this.urls = urls;
    }

    // =====================================================================================================
    // list
    // =====================================================================================================

    /**
     * One trip with its attributed driver, vehicle, matching dispatch, odometer readings and per-trip alarm and
     * geofence counts. Aliases: tr trips, d devices, v vehicles, g device_groups, r driver, ds dispatch.
     */
    private static final String BASE = """
            SELECT tr.id, tr.tenant_id, tr.device_id, d.name AS device_name, d.terminal_no, v.id AS vehicle_id,
                   v.vehicle_number, d.group_id, g.name AS group_name,
                   COALESCE(tr.driver_id, ad.driver_id) AS driver_id, r.name AS driver_name, r.phone AS driver_phone,
                   CASE WHEN tr.driver_id IS NOT NULL THEN 'TRIP' WHEN ad.driver_id IS NOT NULL THEN 'ASSIGNMENT'
                        ELSE 'NONE' END AS driver_attribution,
                   tr.start_time, tr.end_time, tr.start_lat, tr.start_lon, tr.end_lat, tr.end_lon, tr.distance_km,
                   CAST(DATEDIFF(SECOND, tr.start_time, COALESCE(tr.end_time, SYSUTCDATETIME())) AS bigint) AS duration_seconds,
                   tr.driving_seconds, tr.idle_seconds, tr.max_speed_kmh, tr.avg_speed_kmh, tr.stop_count,
                   tr.created_at, ps.mileage_km AS odo_start, pe.mileage_km AS odo_end,
                   ds.id AS dispatch_id, ds.title AS dispatch_title, ds.origin, ds.destination,
                   COALESCE(ac.ai_count, 0) AS ai_count, COALESCE(ac.routine_count, 0) AS routine_count,
                   COALESCE(ac.platform_count, 0) AS platform_count, COALESCE(ac.safety_count, 0) AS safety_count,
                   COALESCE(ac.severe_count, 0) AS severe_count, COALESCE(ac.open_count, 0) AS open_count,
                   COALESCE(ac.penalty, 0) AS penalty, COALESCE(ac.worst_severity, 99) AS worst_severity,
                   COALESCE(ac.type_hits, 0) AS type_hits, COALESCE(gc.n, 0) AS geofence_count
            FROM dbo.trips tr
            JOIN dbo.devices d ON d.id = tr.device_id
            LEFT JOIN dbo.vehicles v ON v.id = d.vehicle_id AND v.tenant_id = d.tenant_id
            LEFT JOIN dbo.device_groups g ON g.id = d.group_id
            OUTER APPLY (SELECT TOP 1 x.driver_id FROM dbo.device_driver_assignments x
                         WHERE x.tenant_id = tr.tenant_id AND x.device_id = tr.device_id
                           AND x.assigned_from <= tr.start_time
                           AND (x.assigned_to IS NULL OR x.assigned_to > tr.start_time)
                         ORDER BY x.assigned_from DESC) ad
            LEFT JOIN dbo.drivers r ON r.id = COALESCE(tr.driver_id, ad.driver_id)
            OUTER APPLY (SELECT TOP 1 p.mileage_km FROM dbo.device_positions p
                         WHERE p.device_id = tr.device_id AND p.device_time >= tr.start_time
                           AND p.device_time <= COALESCE(tr.end_time, SYSUTCDATETIME()) AND p.mileage_km IS NOT NULL
                         ORDER BY p.device_time) ps
            OUTER APPLY (SELECT TOP 1 p.mileage_km FROM dbo.device_positions p
                         WHERE p.device_id = tr.device_id AND p.device_time >= tr.start_time
                           AND p.device_time <= COALESCE(tr.end_time, SYSUTCDATETIME()) AND p.mileage_km IS NOT NULL
                         ORDER BY p.device_time DESC) pe
            OUTER APPLY (SELECT TOP 1 s.id, s.title, s.origin, s.destination
                         FROM dbo.dispatches s
                         WHERE s.tenant_id = tr.tenant_id AND s.device_id = tr.device_id
                           AND s.status NOT IN ('CANCELLED', 'DECLINED')
                           AND COALESCE(s.started_at, s.scheduled_start) <= COALESCE(tr.end_time, SYSUTCDATETIME())
                           AND COALESCE(s.completed_at, s.scheduled_end) >= tr.start_time
                         ORDER BY ABS(DATEDIFF(SECOND, COALESCE(s.started_at, s.scheduled_start), tr.start_time))) ds
            OUTER APPLY (SELECT SUM(CASE WHEN a.alarm_type_id NOT IN %1$s AND t.category IN (1, 2, 4, 5) THEN 1 ELSE 0 END) AS ai_count,
                                SUM(CASE WHEN a.alarm_type_id NOT IN %1$s AND t.category = 3 THEN 1 ELSE 0 END) AS routine_count,
                                SUM(CASE WHEN a.alarm_type_id IN %1$s THEN 1 ELSE 0 END) AS platform_count,
                                SUM(CASE WHEN a.alarm_type_id NOT IN %1$s THEN 1 ELSE 0 END) AS safety_count,
                                SUM(CASE WHEN a.alarm_type_id NOT IN %1$s AND a.severity = 1 THEN 1 ELSE 0 END) AS severe_count,
                                SUM(CASE WHEN a.alarm_type_id NOT IN %1$s AND a.handling_status IN %2$s THEN 1 ELSE 0 END) AS open_count,
                                SUM(CASE WHEN a.alarm_type_id NOT IN %1$s THEN %3$s ELSE 0 END) AS penalty,
                                MIN(CASE WHEN a.alarm_type_id NOT IN %1$s THEN a.severity END) AS worst_severity,
                                SUM(CASE WHEN :typeAll = 0 AND a.alarm_type_id IN (:types) THEN 1 ELSE 0 END) AS type_hits
                         FROM dbo.alarms a JOIN dbo.alarm_types t ON t.id = a.alarm_type_id
                         WHERE a.tenant_id = tr.tenant_id AND a.device_id = tr.device_id
                           AND a.alarm_time >= tr.start_time
                           AND a.alarm_time <= COALESCE(tr.end_time, SYSUTCDATETIME())) ac
            OUTER APPLY (SELECT COUNT(*) AS n FROM dbo.geofence_events e
                         WHERE e.tenant_id = tr.tenant_id AND e.device_id = tr.device_id
                           AND e.event_time >= tr.start_time
                           AND e.event_time <= COALESCE(tr.end_time, SYSUTCDATETIME())) gc
            """.formatted(AlertSql.NON_SAFETY_TYPES, AlertSql.OPEN_STATUSES, AlertSql.PENALTY);

    private static final String LIST_WHERE = """
             WHERE (:tenantId = 0 OR tr.tenant_id = :tenantId) AND tr.start_time >= :from AND tr.start_time < :to
               AND (:driverId IS NULL OR COALESCE(tr.driver_id, ad.driver_id) = :driverId)
               AND (:deviceAll = 1 OR tr.device_id IN (:devices))
               AND (:vehicleId IS NULL OR v.id = :vehicleId)
               AND (:groupId IS NULL OR d.group_id = :groupId)
               AND (:status IS NULL OR (:status = 'COMPLETED' AND tr.end_time IS NOT NULL)
                    OR (:status = 'IN_PROGRESS' AND tr.end_time IS NULL))
               AND (:minKm IS NULL OR tr.distance_km >= :minKm) AND (:maxKm IS NULL OR tr.distance_km <= :maxKm)
               AND (:hasAlerts IS NULL OR (:hasAlerts = 1 AND COALESCE(ac.safety_count, 0) > 0)
                    OR (:hasAlerts = 0 AND COALESCE(ac.safety_count, 0) = 0))
               AND (:maxSeverity IS NULL OR COALESCE(ac.worst_severity, 99) <= :maxSeverity)
               AND (:typeAll = 1 OR COALESCE(ac.type_hits, 0) > 0)
               AND (:kw IS NULL OR LOWER(d.name) LIKE :kw OR d.terminal_no LIKE :kw OR LOWER(v.vehicle_number) LIKE :kw
                    OR LOWER(r.name) LIKE :kw OR LOWER(ds.title) LIKE :kw OR LOWER(ds.origin) LIKE :kw
                    OR LOWER(ds.destination) LIKE :kw)
            """;

    @Transactional(readOnly = true)
    public TripListDto list(long tenantId, TripFilter f, double idleLitresPerHour) {
        TimeRanges.Range range = TimeRanges.of(f.from(), f.to(), DEFAULT_RANGE, MAX_RANGE);
        String status = f.status() == null ? null : f.status().trim().toUpperCase(Locale.ROOT);
        if (status != null && !Set.of("COMPLETED", "IN_PROGRESS").contains(status)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "status must be COMPLETED or IN_PROGRESS");
        }
        if (f.minDistanceKm() != null && f.maxDistanceKm() != null && f.minDistanceKm().compareTo(f.maxDistanceKm()) > 0) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "minDistanceKm may not exceed maxDistanceKm");
        }
        if (f.driverId() != null) {
            driverService.load(tenantId, f.driverId()); // 404 for an unknown driver
        }
        String order = order(f.sort());
        String kw = f.keyword() == null || f.keyword().isBlank() ? null
                : "%" + f.keyword().trim().toLowerCase(Locale.ROOT) + "%";
        boolean deviceAll = f.deviceIds() == null || f.deviceIds().isEmpty();
        boolean typeAll = f.alarmTypeIds() == null || f.alarmTypeIds().isEmpty();
        MapSqlParameterSource p = params(tenantId, range.from(), range.to())
                .addValue("driverId", f.driverId(), Types.BIGINT)
                .addValue("deviceAll", deviceAll, Types.BIT).addValue("devices", deviceAll ? List.of(-1L) : f.deviceIds())
                .addValue("vehicleId", f.vehicleId(), Types.BIGINT).addValue("groupId", f.groupId(), Types.BIGINT)
                .addValue("status", status, Types.VARCHAR)
                .addValue("minKm", f.minDistanceKm(), Types.DECIMAL).addValue("maxKm", f.maxDistanceKm(), Types.DECIMAL)
                .addValue("hasAlerts", f.hasAlerts(), Types.BIT)
                .addValue("maxSeverity", f.maxSeverity(), Types.SMALLINT)
                .addValue("typeAll", typeAll, Types.BIT).addValue("types", typeAll ? List.of(-1) : f.alarmTypeIds())
                .addValue("kw", kw, Types.VARCHAR)
                .addValue("offset", (long) (f.pageNumber() - 1) * f.pageSize()).addValue("size", f.pageSize());
        String cte = "WITH base AS (" + BASE + LIST_WHERE + ") ";

        Map<String, Object> t = jdbc.queryForMap(cte + """
                SELECT COUNT(*) AS trips, SUM(CASE WHEN end_time IS NULL THEN 1 ELSE 0 END) AS open_trips,
                       COUNT(DISTINCT driver_id) AS drivers, COUNT(DISTINCT device_id) AS vehicles,
                       COALESCE(SUM(distance_km), 0) AS distance, COALESCE(SUM(duration_seconds), 0) AS duration,
                       COALESCE(SUM(CAST(driving_seconds AS bigint)), 0) AS driving,
                       COALESCE(SUM(CAST(idle_seconds AS bigint)), 0) AS idle, MAX(max_speed_kmh) AS max_speed,
                       COALESCE(SUM(ai_count), 0) AS ai, COALESCE(SUM(routine_count), 0) AS routine,
                       COALESCE(SUM(platform_count), 0) AS platform, COALESCE(SUM(severe_count), 0) AS severe,
                       COALESCE(SUM(open_count), 0) AS open_alerts, COALESCE(SUM(geofence_count), 0) AS geofence,
                       COALESCE(SUM(penalty), 0) AS penalty,
                       SUM(CASE WHEN safety_count > 0 THEN 1 ELSE 0 END) AS with_alerts
                FROM base
                """, p);
        List<TripRow> rows = jdbc.queryForList(cte + "SELECT * FROM base ORDER BY " + order
                + " OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p).stream()
                .map(r -> tripRow(r, idleLitresPerHour)).toList();

        int count = Rows.count(t, "trips");
        BigDecimal km = nz(Rows.decimal(t, "distance"));
        long duration = nzl(Rows.lng(t, "duration"));
        long driving = nzl(Rows.lng(t, "driving"));
        long idle = nzl(Rows.lng(t, "idle"));
        BigDecimal score = SafetyService.score(Rows.count(t, "penalty"), km);
        TripTotals totals = new TripTotals(count, count - Rows.count(t, "open_trips"), Rows.count(t, "open_trips"),
                Rows.count(t, "drivers"), Rows.count(t, "vehicles"), km, duration, driving, idle,
                percent(idle, driving + idle),
                count == 0 ? BigDecimal.ZERO : km.divide(BigDecimal.valueOf(count), 3, RoundingMode.HALF_UP),
                count == 0 ? 0 : duration / count, Rows.flt(t, "max_speed"), Rows.count(t, "ai"),
                Rows.count(t, "routine"), Rows.count(t, "platform"), Rows.count(t, "severe"),
                Rows.count(t, "open_alerts"), Rows.count(t, "geofence"), Rows.count(t, "with_alerts"),
                fuel(idle, idleLitresPerHour), count == 0 ? null : score, count == 0 ? null : SafetyService.grade(score));
        TripFilter normalised = new TripFilter(range.from(), range.to(), f.driverId(), f.deviceIds(), f.vehicleId(),
                f.groupId(), status, f.minDistanceKm(), f.maxDistanceKm(), f.hasAlerts(), f.maxSeverity(),
                f.alarmTypeIds(), f.keyword(), f.sort(), f.pageNumber(), f.pageSize());
        return new TripListDto(Times.now(), range.from(), range.to(), normalised, totals, f.pageNumber(),
                f.pageSize(), count, rows);
    }

    private static TripRow tripRow(Map<String, Object> r, double litresPerHour) {
        BigDecimal km = nz(Rows.decimal(r, "distance_km"));
        int driving = Rows.count(r, "driving_seconds");
        int idle = Rows.count(r, "idle_seconds");
        int penalty = Rows.count(r, "penalty");
        BigDecimal score = SafetyService.score(penalty, km);
        BigDecimal odoStart = Rows.decimal(r, "odo_start");
        BigDecimal odoEnd = Rows.decimal(r, "odo_end");
        return new TripRow(Rows.id(r, "id"), Rows.id(r, "device_id"), Rows.str(r, "device_name"),
                Rows.str(r, "terminal_no"), Rows.lng(r, "vehicle_id"), Rows.str(r, "vehicle_number"),
                Rows.lng(r, "group_id"), Rows.str(r, "group_name"), Rows.lng(r, "driver_id"),
                Rows.str(r, "driver_name"), Rows.str(r, "driver_phone"), Rows.str(r, "driver_attribution"),
                Rows.instant(r, "start_time"), Rows.instant(r, "end_time"), Rows.instant(r, "end_time") == null,
                nzl(Rows.lng(r, "duration_seconds")), driving, idle, percent(idle, driving + (long) idle),
                new Place(Rows.dbl(r, "start_lat"), Rows.dbl(r, "start_lon"), Rows.str(r, "origin")),
                new Place(Rows.dbl(r, "end_lat"), Rows.dbl(r, "end_lon"), Rows.str(r, "destination")),
                km, odoStart, odoEnd, odoDistance(odoStart, odoEnd), Rows.flt(r, "max_speed_kmh"),
                Rows.flt(r, "avg_speed_kmh"), Rows.count(r, "stop_count"), Rows.count(r, "ai_count"),
                Rows.count(r, "routine_count"), Rows.count(r, "platform_count"), Rows.count(r, "severe_count"),
                Rows.count(r, "open_count"), Rows.count(r, "geofence_count"), penalty, score,
                SafetyService.grade(score), fuel(idle, litresPerHour), Rows.lng(r, "dispatch_id"),
                Rows.str(r, "dispatch_title"));
    }

    private static String order(String sort) {
        if (sort == null || sort.isBlank()) {
            return "start_time DESC, id DESC";
        }
        String[] parts = sort.split(",");
        String column = SORTS.get(parts[0].trim());
        if (column == null) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "sort must be one of " + new TreeMap<>(SORTS).keySet());
        }
        String dir = parts.length > 1 ? parts[1].trim().toUpperCase(Locale.ROOT) : "DESC";
        if (!dir.equals("ASC") && !dir.equals("DESC")) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "sort direction must be asc or desc");
        }
        return column + " " + dir + ", id " + dir;
    }

    // =====================================================================================================
    // detail
    // =====================================================================================================

    @Transactional(readOnly = true)
    public TripReportDto detail(long tenantId, long tripId, Options options) {
        Map<String, Object> t = jdbc.queryForList(BASE
                        + " WHERE (:tenantId = 0 OR tr.tenant_id = :tenantId) AND tr.id = :tripId",
                params(tenantId, null, null).addValue("tripId", tripId)
                        .addValue("typeAll", true, Types.BIT).addValue("types", List.of(-1)))
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("Trip"));
        long tripTenant = Rows.id(t, "tenant_id");
        long deviceId = Rows.id(t, "device_id");
        Instant start = Rows.instant(t, "start_time");
        Instant endTime = Rows.instant(t, "end_time");
        Instant end = endTime == null ? Times.now() : endTime;
        Instant endExclusive = end.plusMillis(1);
        BigDecimal km = nz(Rows.decimal(t, "distance_km"));
        int driving = Rows.count(t, "driving_seconds");
        int idle = Rows.count(t, "idle_seconds");

        // vehicle and driver
        Map<String, Object> dev = device(tripTenant, deviceId);
        VehicleSection vehicle = vehicle(dev);
        Long driverId = Rows.lng(t, "driver_id");
        DriverSection driver = driver(tripTenant, driverId, Rows.str(t, "driver_name"),
                Rows.str(t, "driver_attribution"), dev, deviceId, start, end);
        TripDispatch dispatch = dispatch(tripTenant, Rows.lng(t, "dispatch_id"), start);

        // stops, route, speed
        List<StopDto> stops = stops(tripTenant, tripId);
        List<PositionRow> positions = telemetry.positions(tripTenant, deviceId, start, endExclusive,
                MAX_ANALYSED_POINTS + 1);
        boolean positionsTruncated = positions.size() > MAX_ANALYSED_POINTS;
        if (positionsTruncated) {
            positions = positions.subList(0, MAX_ANALYSED_POINTS);
        }
        Place from = new Place(Rows.dbl(t, "start_lat"), Rows.dbl(t, "start_lon"), Rows.str(t, "origin"));
        Place to = new Place(Rows.dbl(t, "end_lat"), Rows.dbl(t, "end_lon"), Rows.str(t, "destination"));
        if (from.lat() == null && !positions.isEmpty()) {
            from = new Place(positions.get(0).lat(), positions.get(0).lon(), from.label());
        }
        if (to.lat() == null && endTime != null && !positions.isEmpty()) {
            PositionRow last = positions.get(positions.size() - 1);
            to = new Place(last.lat(), last.lon(), to.label());
        }
        List<RoutePoint> route = options.includeRoute() ? downsample(positions, options.maxRoutePoints()) : List.of();
        LocationSection locations = new LocationSection(from, to, stops, positions.size(), route.size(),
                positionsTruncated || (options.includeRoute() && route.size() < positions.size()),
                bounds(positions), route);
        SpeedSection speed = speed(positions, km, driving, Rows.flt(t, "max_speed_kmh"),
                Rows.flt(t, "avg_speed_kmh"), options.speedLimitKmh());

        // mileage
        BigDecimal odoStart = Rows.decimal(t, "odo_start");
        BigDecimal odoEnd = Rows.decimal(t, "odo_end");
        MileageSection mileage = new MileageSection(km, odoStart, odoEnd, odoDistance(odoStart, odoEnd),
                gpsDistance(positions), Rows.decimal(dev, "mileage_km"), fuel(idle, options.idleLitresPerHour()),
                driving <= 0 ? null : round1(km.doubleValue() * 3600 / driving),
                vendorMileage(tripTenant, deviceId, start, end));

        // alarms raised during the trip
        List<AlertRow> all = alertRepo.forDevice(tripTenant, deviceId, start, endExclusive, MAX_ALARMS + 1);
        boolean alarmsTruncated = all.size() > MAX_ALARMS;
        if (alarmsTruncated) {
            all = all.subList(0, MAX_ALARMS);
        }
        Map<Long, List<EvidenceRow>> evidence = options.includeEvidence() ? evidence(tripTenant, all) : Map.of();
        List<AlertRow> platform = all.stream().filter(a -> isPlatform(a)).toList();
        List<AlertRow> safety = all.stream().filter(a -> !isPlatform(a)).toList();
        List<AlertRow> ai = safety.stream().filter(a -> !"ROUTINE".equals(a.kind())).toList();
        List<AlertRow> routine = safety.stream().filter(a -> "ROUTINE".equals(a.kind())).toList();
        int penalty = safety.stream().mapToInt(JourneyReportService::penalty).sum();
        BigDecimal score = SafetyService.score(penalty, km);
        String grade = SafetyService.grade(score);
        SafetySection safetySection = new SafetySection(safety.size(),
                (int) safety.stream().filter(a -> a.severity() == 1).count(), penalty,
                km.signum() == 0 ? null : round1(safety.size() * 100.0 / km.doubleValue()), score, grade,
                rating(grade));

        // other events
        GeofenceSection geofences = geofences(tripTenant, deviceId, start, endExclusive);
        PassengerSection passengers = passengers(tripTenant, deviceId, start, endExclusive,
                vehicle.passengerCapacity());
        List<AlcoholCheck> alcohol = alcohol(tripTenant, deviceId, start.minus(CHECKLIST_LOOKBACK), endExclusive);
        Checklist checklist = checklist(tripTenant, driverId, deviceId, Rows.lng(t, "dispatch_id"), start, end);
        List<MediaItem> media = media(tripTenant, deviceId, start, endExclusive);
        List<VideoFile> videos = videos(tripTenant, deviceId, start, end);

        TripInfo info = new TripInfo(tripId, start, endTime, endTime == null,
                endTime == null ? "IN_PROGRESS" : "COMPLETED", Duration.between(start, end).getSeconds(), driving,
                idle, percent(idle, driving + (long) idle), Math.max(Rows.count(t, "stop_count"), stops.size()),
                (int) stops.stream().filter(s -> "PARKING".equals(s.stopType())).count(),
                (int) stops.stream().filter(s -> "IDLING".equals(s.stopType())).count(),
                stopSeconds(stops, "PARKING", end), stopSeconds(stops, "IDLING", end), Rows.instant(t, "created_at"));

        List<TimelineEvent> timeline = timeline(info, from, to, stops, ai, routine, platform, geofences.events(),
                speed.overspeeds(), passengers, alcohol, checklist, media);

        return new TripReportDto(Times.now(), options, info, vehicle, driver, dispatch, locations, mileage, speed,
                safetySection, alertSection(ai, evidence, alarmsTruncated),
                alertSection(routine, evidence, alarmsTruncated), alertSection(platform, evidence, alarmsTruncated),
                geofences, passengers, alcohol, checklist, media, videos, timeline);
    }

    // ---- vehicle / driver / dispatch ---------------------------------------------------------------------

    Map<String, Object> device(long tenantId, long deviceId) {
        return jdbc.queryForMap("""
                SELECT d.id, d.name, d.terminal_no, d.sim_number, d.plate_color, d.group_id, g.name AS group_name,
                       m.name AS model_name, d.camera_count, d.expires_at, d.insurance_due_at, d.maintenance_due_at,
                       d.driver_name, d.driver_phone, d.driving_license, d.driver_card,
                       v.id AS vehicle_id, v.vehicle_number, v.vehicle_type, v.make, v.model, v.year_of_manufacture,
                       v.color, v.passenger_capacity, s.mileage_km
                FROM dbo.devices d
                LEFT JOIN dbo.device_groups g ON g.id = d.group_id
                LEFT JOIN dbo.device_models m ON m.id = d.model_id
                LEFT JOIN dbo.vehicles v ON v.id = d.vehicle_id AND v.tenant_id = d.tenant_id
                LEFT JOIN dbo.device_latest_state s ON s.device_id = d.id
                WHERE d.tenant_id = :tenantId AND d.id = :id
                """, Map.of("tenantId", tenantId, "id", deviceId));
    }

    static VehicleSection vehicle(Map<String, Object> r) {
        Short cameras = Rows.small(r, "camera_count");
        return new VehicleSection(Rows.id(r, "id"), Rows.str(r, "name"), Rows.str(r, "terminal_no"),
                Rows.str(r, "sim_number"), Rows.str(r, "plate_color"), Rows.lng(r, "group_id"),
                Rows.str(r, "group_name"), Rows.str(r, "model_name"), cameras == null ? 0 : cameras,
                Rows.lng(r, "vehicle_id"), Rows.str(r, "vehicle_number"), Rows.str(r, "vehicle_type"),
                Rows.str(r, "make"), Rows.str(r, "model"), Rows.small(r, "year_of_manufacture"), Rows.str(r, "color"),
                Rows.small(r, "passenger_capacity"), Rows.instant(r, "insurance_due_at"),
                Rows.instant(r, "maintenance_due_at"), Rows.instant(r, "expires_at"));
    }

    DriverSection driver(long tenantId, Long driverId, String name, String attribution,
                                 Map<String, Object> dev, long deviceId, Instant start, Instant end) {
        VendorDriver vendor = Rows.str(dev, "driver_name") == null && Rows.str(dev, "driving_license") == null ? null
                : new VendorDriver(Rows.str(dev, "driver_name"), Rows.str(dev, "driver_phone"),
                Rows.str(dev, "driving_license"), Rows.str(dev, "driver_card"));
        if (driverId == null) {
            return new DriverSection(null, vendor == null ? null : vendor.name(), attribution, null, vendor, null);
        }
        DriverDto profile = driverRepo.findActive(tenantId, driverId).map(x -> driverService.get(tenantId, driverId))
                .orElse(null);
        ShiftInfo shift = jdbc.queryForList("""
                SELECT TOP 1 id, started_at, ended_at, start_odometer_km, end_odometer_km, note
                FROM dbo.driver_shifts
                WHERE tenant_id = :tenantId AND driver_id = :driverId AND (device_id IS NULL OR device_id = :deviceId)
                  AND started_at <= :end AND (ended_at IS NULL OR ended_at >= :start)
                ORDER BY started_at DESC
                """, params(tenantId, null, null).addValue("driverId", driverId).addValue("deviceId", deviceId)
                .addValue("start", Times.utc(start), Types.TIMESTAMP).addValue("end", Times.utc(end), Types.TIMESTAMP))
                .stream().map(r -> new ShiftInfo(Rows.id(r, "id"), Rows.instant(r, "started_at"),
                        Rows.instant(r, "ended_at"), Rows.decimal(r, "start_odometer_km"),
                        Rows.decimal(r, "end_odometer_km"), Rows.str(r, "note"))).findFirst().orElse(null);
        return new DriverSection(driverId, profile != null ? profile.name() : name, attribution, profile, vendor, shift);
    }

    private TripDispatch dispatch(long tenantId, Long dispatchId, Instant tripStart) {
        if (dispatchId == null) {
            return null;
        }
        return jdbc.queryForList("""
                SELECT id, title, origin, destination, status, scheduled_start, scheduled_end, started_at, completed_at
                FROM dbo.dispatches WHERE tenant_id = :tenantId AND id = :id
                """, Map.of("tenantId", tenantId, "id", dispatchId)).stream().map(r -> {
            Instant scheduled = Rows.instant(r, "scheduled_start");
            return new TripDispatch(Rows.id(r, "id"), Rows.str(r, "title"), Rows.str(r, "origin"),
                    Rows.str(r, "destination"), Rows.str(r, "status"), scheduled, Rows.instant(r, "scheduled_end"),
                    Rows.instant(r, "started_at"), Rows.instant(r, "completed_at"),
                    scheduled == null ? null : Duration.between(scheduled, tripStart).getSeconds());
        }).findFirst().orElse(null);
    }

    // ---- locations / speed / mileage ---------------------------------------------------------------------

    List<StopDto> stops(long tenantId, long tripId) {
        return jdbc.queryForList("""
                SELECT id, stop_type, start_time, end_time, lat, lon, address FROM dbo.trip_stops
                WHERE tenant_id = :tenantId AND trip_id = :tripId ORDER BY start_time
                """, Map.of("tenantId", tenantId, "tripId", tripId)).stream()
                .map(r -> new StopDto(Rows.id(r, "id"), Rows.str(r, "stop_type"), Rows.instant(r, "start_time"),
                        Rows.instant(r, "end_time"), Rows.dbl(r, "lat"), Rows.dbl(r, "lon"), Rows.str(r, "address")))
                .toList();
    }

    /** Keeps the first and last point and an even spread in between. */
    static List<RoutePoint> downsample(List<PositionRow> rows, int max) {
        int n = rows.size();
        List<RoutePoint> out = new ArrayList<>(Math.min(n, max));
        if (n == 0) {
            return out;
        }
        if (n <= max) {
            rows.forEach(r -> out.add(point(r)));
            return out;
        }
        double step = (n - 1) / (double) (max - 1);
        int previous = -1;
        for (int i = 0; i < max; i++) {
            int index = (int) Math.round(i * step);
            if (index != previous) {
                out.add(point(rows.get(index)));
                previous = index;
            }
        }
        return out;
    }

    private static RoutePoint point(PositionRow r) {
        return new RoutePoint(r.deviceTime(), r.lat(), r.lon(), r.speedKmh(), r.directionDeg(), r.mileageKm(),
                r.runState());
    }

    static Bounds bounds(List<PositionRow> rows) {
        if (rows.isEmpty()) {
            return null;
        }
        double minLat = 90, minLon = 180, maxLat = -90, maxLon = -180;
        for (PositionRow r : rows) {
            minLat = Math.min(minLat, r.lat());
            maxLat = Math.max(maxLat, r.lat());
            minLon = Math.min(minLon, r.lon());
            maxLon = Math.max(maxLon, r.lon());
        }
        return new Bounds(minLat, minLon, maxLat, maxLon);
    }

    static SpeedSection speed(List<PositionRow> rows, BigDecimal km, int drivingSeconds, Float recordedMax,
                              Float recordedAvg, double limit) {
        long[] bandSeconds = new long[6];
        String[] bandNames = {"0", "1-20", "21-40", "41-60", "61-80", "80+"};
        List<OverspeedEpisode> episodes = new ArrayList<>();
        Instant epStart = null;
        Instant epEnd = null;
        float epMax = 0;
        PositionRow epFirst = null;
        long overspeedSeconds = 0;
        double movingKmh = 0;
        long movingSeconds = 0;
        Float pointMax = null;
        for (int i = 0; i < rows.size(); i++) {
            PositionRow r = rows.get(i);
            float v = r.speedKmh() == null ? 0 : r.speedKmh();
            if (r.speedKmh() != null && (pointMax == null || v > pointMax)) {
                pointMax = v;
            }
            long gap = 0;
            if (i + 1 < rows.size()) {
                gap = Duration.between(r.deviceTime(), rows.get(i + 1).deviceTime()).getSeconds();
                if (gap > MAX_POINT_GAP.getSeconds() || gap < 0) {
                    gap = 0;
                }
            }
            bandSeconds[band(v)] += gap;
            if (v > 0) {
                movingKmh += v * gap;
                movingSeconds += gap;
            }
            if (v > limit) {
                if (epStart == null) {
                    epStart = r.deviceTime();
                    epFirst = r;
                    epMax = 0;
                }
                epMax = Math.max(epMax, v);
                epEnd = gap > 0 ? rows.get(i + 1).deviceTime() : r.deviceTime();
                overspeedSeconds += gap;
                if (gap == 0) { // last point or a data gap: the episode ends here
                    episodes.add(new OverspeedEpisode(epStart, epEnd, Duration.between(epStart, epEnd).getSeconds(),
                            epMax, epFirst.lat(), epFirst.lon()));
                    epStart = null;
                }
            } else if (epStart != null) {
                episodes.add(new OverspeedEpisode(epStart, epEnd, Duration.between(epStart, epEnd).getSeconds(), epMax,
                        epFirst.lat(), epFirst.lon()));
                epStart = null;
            }
        }
        if (epStart != null) {
            episodes.add(new OverspeedEpisode(epStart, epEnd, Duration.between(epStart, epEnd).getSeconds(), epMax,
                    epFirst.lat(), epFirst.lon()));
        }
        long total = 0;
        for (long s : bandSeconds) {
            total += s;
        }
        List<SpeedBand> bands = new ArrayList<>();
        for (int i = 0; i < bandSeconds.length; i++) {
            bands.add(new SpeedBand(bandNames[i], bandSeconds[i], percent(bandSeconds[i], total)));
        }
        Float max = recordedMax != null && (pointMax == null || recordedMax >= pointMax) ? recordedMax : pointMax;
        Float avg = recordedAvg != null ? recordedAvg
                : drivingSeconds > 0 ? (float) round1(km.doubleValue() * 3600 / drivingSeconds) : null;
        return new SpeedSection(max, avg, movingSeconds == 0 ? null : round1(movingKmh / movingSeconds), limit,
                episodes.size(), overspeedSeconds, episodes, bands);
    }

    private static int band(float v) {
        if (v <= 0) {
            return 0;
        }
        if (v <= 20) {
            return 1;
        }
        if (v <= 40) {
            return 2;
        }
        if (v <= 60) {
            return 3;
        }
        return v <= 80 ? 4 : 5;
    }

    static BigDecimal gpsDistance(List<PositionRow> rows) {
        if (rows.size() < 2) {
            return null;
        }
        double km = 0;
        for (int i = 1; i < rows.size(); i++) {
            km += haversineKm(rows.get(i - 1).lat(), rows.get(i - 1).lon(), rows.get(i).lat(), rows.get(i).lon());
        }
        return BigDecimal.valueOf(km).setScale(3, RoundingMode.HALF_UP);
    }

    static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2) + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 6371.0088 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    List<VendorMileage> vendorMileage(long tenantId, long deviceId, Instant start, Instant end) {
        LocalDate first = LocalDate.ofInstant(start, ZoneOffset.UTC);
        LocalDate last = LocalDate.ofInstant(end, ZoneOffset.UTC);
        return jdbc.queryForList("""
                SELECT period_start, period_end, distance_km, start_mileage_km, end_mileage_km
                FROM dbo.device_mileage_reports
                WHERE tenant_id = :tenantId AND device_id = :deviceId AND period_start <= :last AND period_end >= :first
                ORDER BY period_start
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", deviceId)
                .addValue("first", Rows.sqlDate(first), Types.DATE).addValue("last", Rows.sqlDate(last), Types.DATE))
                .stream().map(r -> new VendorMileage(Rows.date(r, "period_start"), Rows.date(r, "period_end"),
                        Rows.decimal(r, "distance_km"), Rows.decimal(r, "start_mileage_km"),
                        Rows.decimal(r, "end_mileage_km"))).toList();
    }

    // ---- alarms ------------------------------------------------------------------------------------------

    /** Photos / videos attached to the alarms (dbo.alarm_media), by alarm id. */
    Map<Long, List<EvidenceRow>> evidence(long tenantId, List<AlertRow> alarms) {
        if (alarms.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<EvidenceRow>> result = new LinkedHashMap<>();
        jdbc.queryForList("""
                SELECT id, alarm_id, media_type, channel, vendor_url, status, content_type, size_bytes, duration_ms,
                       stored_at, created_at
                FROM dbo.alarm_media WHERE tenant_id = :tenantId AND alarm_id IN (:ids) ORDER BY alarm_id, media_type, id
                """, new MapSqlParameterSource("tenantId", tenantId)
                .addValue("ids", alarms.stream().map(AlertRow::id).toList()))
                .forEach(r -> result.computeIfAbsent(Rows.id(r, "alarm_id"), k -> new ArrayList<>())
                        .add(new EvidenceRow(Rows.id(r, "id"), Rows.str(r, "media_type"), Rows.small(r, "channel"),
                                urls.resolve(Rows.str(r, "vendor_url")), Rows.str(r, "status"),
                                Rows.str(r, "content_type"), Rows.lng(r, "size_bytes"), Rows.integer(r, "duration_ms"),
                                Rows.instant(r, "stored_at"), Rows.instant(r, "created_at"))));
        return result;
    }

    static boolean isPlatform(AlertRow a) {
        return a.alarmTypeId() == AlertSql.PASSENGER_COUNT_MISMATCH;
    }

    static AlertSection alertSection(List<AlertRow> alarms, Map<Long, List<EvidenceRow>> evidence,
                                             boolean truncated) {
        return new AlertSection(alarms.size(),
                (int) alarms.stream().filter(a -> Set.of("NEW", "ACKNOWLEDGED", "IN_PROGRESS")
                        .contains(a.handlingStatus())).count(),
                (int) alarms.stream().filter(a -> "RESOLVED".equals(a.handlingStatus())).count(),
                (int) alarms.stream().filter(a -> "DISMISSED".equals(a.handlingStatus())).count(),
                (int) alarms.stream().filter(a -> "FALSE_POSITIVE".equals(a.handlingOutcome())).count(),
                (int) alarms.stream().filter(a -> a.severity() == 1).count(),
                alarms.stream().collect(Collectors.groupingBy(AlertRow::severity, TreeMap::new, Collectors.counting()))
                        .entrySet().stream().map(e -> new Count(String.valueOf(e.getKey()),
                                severityLabel(e.getKey()), e.getValue().intValue())).toList(),
                counts(alarms, a -> String.valueOf(a.alarmTypeId()), AlertRow::alarmName), truncated,
                alarms.stream().map(a -> new AlertItem(a, evidence.getOrDefault(a.id(), List.of()))).toList());
    }

    // ---- geofences / passengers / alcohol / checklist / media --------------------------------------------

    GeofenceSection geofences(long tenantId, long deviceId, Instant start, Instant endExclusive) {
        var page = geofenceEvents.search(tenantId, start, endExclusive, null, deviceId, null, 1, MAX_GEOFENCE_EVENTS);
        List<GeofenceEventDto> events = page.getContent().stream()
                .sorted(Comparator.comparing(GeofenceEventDto::eventTime)).toList();
        Map<String, Integer> byType = new TreeMap<>();
        events.forEach(e -> byType.merge(e.eventType(), 1, Integer::sum));
        return new GeofenceSection((int) page.getTotalElements(), byType,
                page.getTotalElements() > events.size(), events);
    }

    PassengerSection passengers(long tenantId, long deviceId, Instant start, Instant endExclusive,
                                        Short capacity) {
        MapSqlParameterSource p = params(tenantId, start, endExclusive).addValue("deviceId", deviceId);
        List<StopVisit> visits = jdbc.queryForList("""
                SELECT s.stop_id, s.stop_name, s.lat, s.lon, s.stop_visit_time, s.count_of_people,
                       b.passengers_boarded, b.passengers_alighted, b.passenger_count
                FROM dbo.stops s
                LEFT JOIN dbo.BMS b ON b.device_id = s.device_id AND b.stop_id = s.stop_id AND b.tenant_id = :tenantId
                WHERE s.device_id = :deviceId AND s.stop_visit_time >= :from AND s.stop_visit_time < :to
                ORDER BY s.stop_visit_time
                """, p).stream().map(r -> new StopVisit(Rows.id(r, "stop_id"), Rows.str(r, "stop_name"),
                Rows.decimal(r, "lat"), Rows.decimal(r, "lon"), Rows.instant(r, "stop_visit_time"),
                Rows.integer(r, "count_of_people"), Rows.integer(r, "passengers_boarded"),
                Rows.integer(r, "passengers_alighted"), Rows.integer(r, "passenger_count"))).toList();
        List<PassengerAlert> alerts = jdbc.queryForList("""
                SELECT id, alert_type, stop_name, stop_visit_time, bus_capacity, actual_count, sensor_count,
                       difference, over_capacity_by
                FROM dbo.passenger_alerts
                WHERE tenant_id = :tenantId AND device_id = :deviceId
                  AND stop_visit_time >= :from AND stop_visit_time < :to
                ORDER BY stop_visit_time, id
                """, p).stream().map(r -> new PassengerAlert(Rows.id(r, "id"), Rows.str(r, "alert_type"),
                Rows.str(r, "stop_name"), Rows.instant(r, "stop_visit_time"), Rows.count(r, "bus_capacity"),
                Rows.integer(r, "actual_count"), Rows.integer(r, "sensor_count"), Rows.integer(r, "difference"),
                Rows.integer(r, "over_capacity_by"))).toList();
        Integer maxOnboard = visits.stream()
                .map(v -> v.actualCount() != null ? v.actualCount() : v.sensorCount())
                .filter(Objects::nonNull).max(Integer::compare).orElse(null);
        boolean hasBms = visits.stream().anyMatch(v -> v.boarded() != null);
        return new PassengerSection(capacity, visits.size(), maxOnboard,
                hasBms ? visits.stream().map(StopVisit::boarded).filter(Objects::nonNull).mapToInt(Integer::intValue).sum() : null,
                hasBms ? visits.stream().map(StopVisit::alighted).filter(Objects::nonNull).mapToInt(Integer::intValue).sum() : null,
                visits, alerts);
    }

    List<AlcoholCheck> alcohol(long tenantId, long deviceId, Instant from, Instant to) {
        return jdbc.queryForList("""
                SELECT TOP 100 sensor_id, [timestamp] AS reading_time, sensor_data FROM dbo.sensor
                WHERE tenant_id = :tenantId AND device_id = :deviceId AND sensor_sub_id = :subId AND active_status = 1
                  AND [timestamp] >= :from AND [timestamp] < :to
                ORDER BY [timestamp]
                """, params(tenantId, from, to).addValue("deviceId", deviceId)
                .addValue("subId", AlcoholReadingRepository.ALCOHOL_SENSOR)).stream()
                .map(r -> new AlcoholCheck(Rows.str(r, "sensor_id"), Rows.instant(r, "reading_time"),
                        Rows.str(r, "sensor_data"), DetectionStatus.of(Rows.str(r, "sensor_data")))).toList();
    }

    /** The checklist of the trip's dispatch, else the latest one by the driver / on the vehicle before the trip. */
    Checklist checklist(long tenantId, Long driverId, long deviceId, Long dispatchId, Instant start,
                                Instant end) {
        return jdbc.queryForList("""
                SELECT TOP 1 id, driver_id, submitted_at, all_passed, failed_count, note, items
                FROM dbo.driver_checklists
                WHERE tenant_id = :tenantId
                  AND ((:dispatchId IS NOT NULL AND dispatch_id = :dispatchId)
                       OR ((device_id = :deviceId OR (:driverId IS NOT NULL AND driver_id = :driverId))
                           AND submitted_at >= :from AND submitted_at <= :to))
                ORDER BY CASE WHEN dispatch_id = :dispatchId THEN 0 ELSE 1 END, submitted_at DESC
                """, params(tenantId, start.minus(CHECKLIST_LOOKBACK), end).addValue("deviceId", deviceId)
                .addValue("driverId", driverId, Types.BIGINT).addValue("dispatchId", dispatchId, Types.BIGINT))
                .stream().map(r -> new Checklist(Rows.id(r, "id"), Rows.lng(r, "driver_id"),
                        Rows.instant(r, "submitted_at"), Boolean.TRUE.equals(Rows.bool(r, "all_passed")),
                        Rows.count(r, "failed_count"), Rows.str(r, "note"), Rows.str(r, "items")))
                .findFirst().orElse(null);
    }

    List<MediaItem> media(long tenantId, long deviceId, Instant start, Instant endExclusive) {
        return jdbc.queryForList("""
                SELECT TOP (:limit) id, channel, media_type, trigger_type, captured_at, lat, lon, start_time, end_time,
                       file_path, preview_url
                FROM dbo.device_media
                WHERE tenant_id = :tenantId AND device_id = :deviceId
                  AND COALESCE(captured_at, start_time) >= :from AND COALESCE(captured_at, start_time) < :to
                ORDER BY COALESCE(captured_at, start_time)
                """, params(tenantId, start, endExclusive).addValue("deviceId", deviceId).addValue("limit", MAX_MEDIA))
                .stream().map(r -> new MediaItem(Rows.id(r, "id"), Rows.small(r, "channel"),
                        Short.valueOf((short) 1).equals(Rows.small(r, "media_type")) ? "VIDEO" : "IMAGE",
                        Rows.integer(r, "trigger_type"), Rows.instant(r, "captured_at"), Rows.dbl(r, "lat"),
                        Rows.dbl(r, "lon"), Rows.instant(r, "start_time"), Rows.instant(r, "end_time"),
                        Rows.str(r, "file_path"), Rows.str(r, "preview_url"))).toList();
    }

    /** Recorded video files on the terminal that overlap the trip. */
    List<VideoFile> videos(long tenantId, long deviceId, Instant start, Instant end) {
        return jdbc.queryForList("""
                SELECT TOP (:limit) id, channel, begin_time, end_time, data_type, stream_type, file_size_mb
                FROM dbo.device_video_files
                WHERE tenant_id = :tenantId AND device_id = :deviceId AND begin_time <= :to AND end_time >= :from
                ORDER BY begin_time, channel
                """, params(tenantId, start, end).addValue("deviceId", deviceId).addValue("limit", MAX_MEDIA))
                .stream().map(r -> new VideoFile(Rows.id(r, "id"), Rows.small(r, "channel"),
                        Rows.instant(r, "begin_time"), Rows.instant(r, "end_time"), Rows.small(r, "data_type"),
                        Rows.small(r, "stream_type"), Rows.decimal(r, "file_size_mb"))).toList();
    }

    // ---- timeline ----------------------------------------------------------------------------------------

    static List<TimelineEvent> timeline(TripInfo trip, Place from, Place to, List<StopDto> stops,
                                                List<AlertRow> ai, List<AlertRow> routine, List<AlertRow> platform,
                                                List<GeofenceEventDto> geofence, List<OverspeedEpisode> overspeeds,
                                                PassengerSection passengers, List<AlcoholCheck> alcohol,
                                                Checklist checklist, List<MediaItem> media) {
        List<TimelineEvent> out = new ArrayList<>();
        out.add(new TimelineEvent(trip.startTime(), "TRIP_START", "Trip started", from.label(), null, from.lat(),
                from.lon(), trip.tripId()));
        if (checklist != null) {
            out.add(new TimelineEvent(checklist.submittedAt(), "CHECKLIST", "Pre-trip checklist",
                    checklist.allPassed() ? "All items passed" : checklist.failedCount() + " item(s) failed", null,
                    null, null, checklist.id()));
        }
        alcohol.forEach(a -> out.add(new TimelineEvent(a.time(), "ALCOHOL_TEST", "Alcohol test",
                a.status().name(), null, null, null, null)));
        for (StopDto s : stops) {
            out.add(new TimelineEvent(s.startTime(), "STOP_START", s.stopType() + " started", s.address(), null,
                    s.lat(), s.lon(), s.id()));
            if (s.endTime() != null) {
                out.add(new TimelineEvent(s.endTime(), "STOP_END", s.stopType() + " ended",
                        duration(Duration.between(s.startTime(), s.endTime())), null, s.lat(), s.lon(), s.id()));
            }
        }
        ai.forEach(a -> out.add(alarmEvent("ALERT", a)));
        routine.forEach(a -> out.add(alarmEvent("ALARM", a)));
        platform.forEach(a -> out.add(alarmEvent("PLATFORM_ALERT", a)));
        geofence.forEach(g -> out.add(new TimelineEvent(g.eventTime(), "GEOFENCE",
                "Geofence " + g.eventType().toLowerCase(Locale.ROOT), g.geofenceName(), null, g.lat(), g.lon(),
                g.id())));
        overspeeds.forEach(o -> out.add(new TimelineEvent(o.start(), "OVERSPEED", "Overspeed",
                "max " + o.maxSpeedKmh() + " km/h for " + duration(Duration.ofSeconds(o.durationSeconds())), null,
                o.lat(), o.lon(), null)));
        passengers.visits().forEach(v -> out.add(new TimelineEvent(v.visitTime(), "BUS_STOP", v.stopName(),
                passengerText(v), null, v.lat() == null ? null : v.lat().doubleValue(),
                v.lon() == null ? null : v.lon().doubleValue(), v.stopId())));
        passengers.alerts().forEach(a -> out.add(new TimelineEvent(a.stopVisitTime(), "PASSENGER_ALERT",
                a.alertType(), a.stopName(), null, null, null, a.id())));
        media.forEach(m -> out.add(new TimelineEvent(m.capturedAt() != null ? m.capturedAt() : m.startTime(), "MEDIA",
                m.mediaType().equals("VIDEO") ? "Video captured" : "Photo captured",
                m.channel() == null ? null : "Channel " + m.channel(), null, m.lat(), m.lon(), m.id())));
        if (trip.endTime() != null) {
            out.add(new TimelineEvent(trip.endTime(), "TRIP_END", "Trip ended", to.label(), null, to.lat(), to.lon(),
                    trip.tripId()));
        }
        out.removeIf(e -> e.time() == null);
        out.sort(Comparator.comparing(TimelineEvent::time));
        return out;
    }

    private static TimelineEvent alarmEvent(String type, AlertRow a) {
        String detail = a.speedKmh() == null ? a.address()
                : a.speedKmh() + " km/h" + (a.address() == null ? "" : " - " + a.address());
        return new TimelineEvent(a.alarmTime(), type, a.alarmName(), detail, a.severity(), a.lat(), a.lon(), a.id());
    }

    private static String passengerText(StopVisit v) {
        List<String> parts = new ArrayList<>();
        if (v.sensorCount() != null) {
            parts.add("sensor " + v.sensorCount());
        }
        if (v.boarded() != null) {
            parts.add("boarded " + v.boarded() + ", alighted " + v.alighted() + ", on board " + v.actualCount());
        }
        return parts.isEmpty() ? null : String.join("; ", parts);
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    private static long stopSeconds(List<StopDto> stops, String type, Instant tripEnd) {
        return stops.stream().filter(s -> type.equals(s.stopType()))
                .mapToLong(s -> Duration.between(s.startTime(), s.endTime() == null ? tripEnd : s.endTime())
                        .getSeconds()).sum();
    }

    private static List<Count> counts(List<AlertRow> alerts, Function<AlertRow, String> key,
                                      Function<AlertRow, String> label) {
        Map<String, String> labels = new LinkedHashMap<>();
        Map<String, Integer> n = new LinkedHashMap<>();
        for (AlertRow a : alerts) {
            String k = key.apply(a);
            labels.putIfAbsent(k, label.apply(a));
            n.merge(k, 1, Integer::sum);
        }
        return n.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .map(e -> new Count(e.getKey(), labels.get(e.getKey()), e.getValue())).toList();
    }

    private static String severityLabel(short severity) {
        return switch (severity) {
            case 1 -> "Severe";
            case 2 -> "Moderate";
            case 3 -> "General";
            default -> "Notice";
        };
    }

    static String rating(String grade) {
        return switch (grade) {
            case "A" -> "Excellent";
            case "B" -> "Good";
            case "C" -> "Average";
            default -> "Poor";
        };
    }

    private static String duration(Duration d) {
        long s = d.getSeconds();
        return s >= 3600 ? "%dh %dm".formatted(s / 3600, (s % 3600) / 60)
                : s >= 60 ? "%dm %ds".formatted(s / 60, s % 60) : s + "s";
    }

    static BigDecimal odoDistance(BigDecimal start, BigDecimal end) {
        return start == null || end == null ? null : end.subtract(start).max(BigDecimal.ZERO);
    }

    static BigDecimal fuel(long idleSeconds, double litresPerHour) {
        return BigDecimal.valueOf(idleSeconds * litresPerHour / 3600).setScale(2, RoundingMode.HALF_UP);
    }

    static double percent(long part, long whole) {
        return whole <= 0 ? 0 : round1(part * 100.0 / whole);
    }

    static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static long nzl(Long v) {
        return v == null ? 0 : v;
    }

    private static MapSqlParameterSource params(long tenantId, Instant from, Instant to) {
        return new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(from), Types.TIMESTAMP)
                .addValue("to", Times.utc(to), Types.TIMESTAMP);
    }
}
