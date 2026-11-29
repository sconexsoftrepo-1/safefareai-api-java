package com.safefare.fleet.report;

import com.safefare.fleet.alert.AlertRepository;
import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.alert.AlertSql;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.dispatch.DispatchRepository;
import com.safefare.fleet.dispatch.DispatchService;
import com.safefare.fleet.driver.DriverRepository;
import com.safefare.fleet.driver.DriverService;
import com.safefare.fleet.driver.DriverService.AssignmentDto;
import com.safefare.fleet.driver.DriverService.DriverDto;
import com.safefare.fleet.geofence.GeofenceEventService;
import com.safefare.fleet.geofence.GeofenceEventService.GeofenceEventDto;
import com.safefare.fleet.maintenance.MaintenanceService;
import com.safefare.fleet.maintenance.MaintenanceService.UpcomingDto;
import com.safefare.fleet.safety.SafetyService;
import com.safefare.fleet.trip.TripService.StopDto;
import com.safefare.fleet.workforce.WorkforceService;
import com.safefare.fleet.workforce.WorkforceService.WorkSummary;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Journey report: everything about one vehicle (device) and / or one driver for a period in a single response -
 * vehicle and driver details, trips with origin / destination, distance, odometer and mileage, alerts raised during
 * each trip, driver performance and safety score, dispatches, geofence events and upcoming maintenance.
 * <p>
 * Local data only (dbo.trips, dbo.trip_stops, dbo.device_positions, dbo.device_latest_state, dbo.alarms,
 * dbo.device_mileage_reports, dbo.dispatches, dbo.geofence_events, dbo.drivers, dbo.device_driver_assignments,
 * dbo.vehicles, dbo.devices). Default range last 7 days, at most 31 days.
 * <p>
 * A trip without {@code driver_id} is attributed to the driver assigned to the vehicle at the trip start; an alarm is
 * attributed the same way (see {@link AlertSql#FROM}). Safety scores use the formula of {@link SafetyService} and
 * ignore non-safety alarm types (passenger count mismatch).
 */
@Service
public class JourneyReportService {

    static final Duration DEFAULT_RANGE = Duration.ofDays(7);
    static final Duration MAX_RANGE = Duration.ofDays(31);
    static final int MAX_TRIPS = 500;
    static final int MAX_ALERTS_PER_DEVICE = 2000;
    static final int MAX_ALERT_ITEMS = 1000;
    static final int MAX_GEOFENCE_EVENTS = 200;
    static final int MAX_DISPATCHES = 100;
    static final int MAINTENANCE_WITHIN_DAYS = 30;
    static final int MAINTENANCE_WITHIN_KM = 500;
    static final Duration LATE_START_TOLERANCE = Duration.ofMinutes(15);

    // ---- response ------------------------------------------------------------------------------------

    public record JourneyReportDto(Instant generatedAt, Instant from, Instant to, Scope scope,
                                   JourneySummary summary, List<VehicleInfo> vehicles, List<DriverReport> drivers,
                                   MileageReport mileage, List<JourneyTrip> trips, boolean tripsTruncated,
                                   AlertReport alerts, DispatchReport dispatches, GeofenceReport geofences,
                                   List<UpcomingDto> maintenance) {
    }

    public record Scope(Long deviceId, Long driverId, double idleLitresPerHour, boolean includeAlertItems) {
    }

    public record Count(String key, String label, int count) {
    }

    public record JourneySummary(int tripCount, int completedTrips, int inProgressTrips, BigDecimal totalDistanceKm,
                                 long totalDurationSeconds, long drivingSeconds, long idleSeconds, double idlePercent,
                                 BigDecimal avgTripDistanceKm, long avgTripDurationSeconds, Float maxSpeedKmh,
                                 Double avgSpeedKmh, int totalStops, int alertCount, int alertsDuringTrips,
                                 int severeAlerts, BigDecimal estimatedIdleFuelLitres, BigDecimal safetyScore,
                                 String grade, String rating) {
    }

    public record VehicleInfo(long deviceId, String deviceName, String terminalNo, String simNumber, String plateColor,
                              Long groupId, String groupName, String deviceModel, short cameraCount,
                              Instant activatedAt, Instant serviceExpiresAt, Instant insuranceDueAt,
                              Instant maintenanceDueAt, RegisteredVehicle vehicle, VendorDriver vendorDriver,
                              LiveState live) {
    }

    public record RegisteredVehicle(long id, String vehicleNumber, String vehicleType, String make, String model,
                                    Short yearOfManufacture, String color, Short passengerCapacity, String status) {
    }

    /** Driver data stored on the device at the vendor (may differ from the driver profile). */
    public record VendorDriver(String name, String phone, String drivingLicense, String card) {
    }

    public record LiveState(String status, Instant lastSeenAt, Double lat, Double lon, Float speedKmh,
                            BigDecimal odometerKm, Short batteryPct, String activeAlarm) {
    }

    public record DriverReport(long driverId, String name, DriverDto profile, List<AssignmentDto> assignmentsInPeriod,
                               Performance performance, WorkSummary shiftHours) {
    }

    public record Performance(int tripCount, BigDecimal distanceKm, long drivingSeconds, long idleSeconds,
                              double idlePercent, Float maxSpeedKmh, Double avgSpeedKmh, int alertCount,
                              int severeAlerts, int openAlerts, int falsePositives, int penaltyPoints,
                              Double alertsPer100Km, BigDecimal safetyScore, String grade, String rating,
                              List<Count> bySeverity, List<Count> byType) {
    }

    public record VehicleMileage(long deviceId, String deviceName, BigDecimal tripDistanceKm,
                                 BigDecimal odometerStartKm, BigDecimal odometerEndKm, BigDecimal odometerDistanceKm,
                                 BigDecimal currentOdometerKm, BigDecimal vendorReportedKm) {
    }

    public record DayRow(LocalDate day, int trips, BigDecimal distanceKm, long drivingSeconds, long idleSeconds,
                         int alerts) {
    }

    public record VendorMileage(long deviceId, LocalDate periodStart, LocalDate periodEnd, BigDecimal distanceKm,
                                BigDecimal startMileageKm, BigDecimal endMileageKm) {
    }

    public record MileageReport(BigDecimal totalTripDistanceKm, BigDecimal totalOdometerDistanceKm,
                                BigDecimal avgDailyDistanceKm, List<VehicleMileage> vehicles, List<DayRow> daily,
                                List<VendorMileage> vendorReports) {
    }

    /** {@code label} is the dispatch origin / destination text when the trip matches a dispatch. */
    public record Place(Double lat, Double lon, String label) {
    }

    public record TripDispatch(long id, String title, String origin, String destination, String status,
                               Instant scheduledStart, Instant scheduledEnd) {
    }

    public record JourneyTrip(long tripId, long deviceId, String deviceName, String terminalNo, Long driverId,
                              String driverName, Instant startTime, Instant endTime, boolean inProgress, Place from,
                              Place to, BigDecimal distanceKm, long durationSeconds, int drivingSeconds,
                              int idleSeconds, Float maxSpeedKmh, Float avgSpeedKmh, BigDecimal odometerStartKm,
                              BigDecimal odometerEndKm, BigDecimal estimatedIdleFuelLitres, TripDispatch dispatch,
                              int stopCount, List<StopDto> stops, int alertCount, int severeAlerts, int penaltyPoints,
                              BigDecimal safetyScore, String grade, List<AlertRow> alerts) {
    }

    public record AlertReport(int total, int open, int resolved, int dismissed, int falsePositives, int ai,
                              int routine, int severe, int duringTrips, int outsideTrips, Double avgResolutionMinutes,
                              List<Count> bySeverity, List<Count> byType, List<Count> byHour, List<Count> byOutcome,
                              boolean truncated, List<AlertRow> items) {
    }

    public record DispatchReport(int total, Map<String, Integer> byStatus, int completed, int cancelled,
                                 int declined, int startedLate, boolean truncated, List<DispatchRepository.Row> items) {
    }

    public record GeofenceReport(int total, Map<String, Integer> byType, boolean truncated,
                                 List<GeofenceEventDto> events) {
    }

    // ---- internal rows -------------------------------------------------------------------------------

    private record TripRow(long id, long deviceId, String deviceName, String terminalNo, Long driverId,
                           String driverName, Instant start, Instant end, Double startLat, Double startLon,
                           Double endLat, Double endLon, BigDecimal distanceKm, int drivingSeconds, int idleSeconds,
                           Float maxSpeed, Float avgSpeed, int stopCount, BigDecimal odoStart, BigDecimal odoEnd,
                           TripDispatch dispatch) {

        Instant endOrNow() {
            return end == null ? Times.now() : end;
        }

        boolean contains(AlertRow a) {
            return a.deviceId() == deviceId && !a.alarmTime().isBefore(start) && !a.alarmTime().isAfter(endOrNow());
        }
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final AlertRepository alertRepo;
    private final DriverRepository driverRepo;
    private final DriverService driverService;
    private final DispatchService dispatchService;
    private final GeofenceEventService geofenceEvents;
    private final MaintenanceService maintenanceService;
    private final WorkforceService workforce;

    public JourneyReportService(NamedParameterJdbcTemplate jdbc, AlertRepository alertRepo, DriverRepository driverRepo,
                                DriverService driverService, DispatchService dispatchService,
                                GeofenceEventService geofenceEvents, MaintenanceService maintenanceService,
                                WorkforceService workforce) {
        this.jdbc = jdbc;
        this.alertRepo = alertRepo;
        this.driverRepo = driverRepo;
        this.driverService = driverService;
        this.dispatchService = dispatchService;
        this.geofenceEvents = geofenceEvents;
        this.maintenanceService = maintenanceService;
        this.workforce = workforce;
    }

    @Transactional(readOnly = true)
    public JourneyReportDto report(long tenantId, Long deviceId, Long driverId, Instant from, Instant to,
                                   double idleLitresPerHour, boolean includeAlertItems) {
        if (deviceId == null && driverId == null) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "deviceId or driverId is required");
        }
        TimeRanges.Range range = TimeRanges.of(from, to, DEFAULT_RANGE, MAX_RANGE);
        if (deviceId != null) {
            requireDevice(tenantId, deviceId);
        }
        if (driverId != null) {
            driverService.load(tenantId, driverId); // 404 for an unknown driver
        }

        // 1. trips (driver attributed through assignments when the trip has none)
        List<TripRow> fetched = trips(tenantId, range, deviceId, driverId);
        boolean tripsTruncated = fetched.size() > MAX_TRIPS;
        List<TripRow> tripRows = tripsTruncated ? fetched.subList(0, MAX_TRIPS) : fetched;

        // 2. vehicles in scope: the device, or every vehicle the driver used / was assigned in the period
        Set<Long> deviceIds = new LinkedHashSet<>();
        if (deviceId != null) {
            deviceIds.add(deviceId);
        } else {
            tripRows.forEach(t -> deviceIds.add(t.deviceId()));
            driverRepo.assignmentsOfDriver(tenantId, driverId).stream()
                    .filter(a -> overlaps(a.assignedFrom(), a.assignedTo(), range))
                    .forEach(a -> deviceIds.add(a.deviceId()));
        }
        List<VehicleInfo> vehicles = deviceIds.stream().map(id -> vehicle(tenantId, id)).filter(Objects::nonNull).toList();

        // 3. alerts in the period on those vehicles (only the driver's when driverId is given)
        List<AlertRow> alertRows = new ArrayList<>();
        boolean alertsTruncated = false;
        for (long id : deviceIds) {
            List<AlertRow> rows = alertRepo.forDevice(tenantId, id, range.from(), range.to(), MAX_ALERTS_PER_DEVICE + 1);
            if (rows.size() > MAX_ALERTS_PER_DEVICE) {
                alertsTruncated = true;
                rows = rows.subList(0, MAX_ALERTS_PER_DEVICE);
            }
            rows.stream().filter(a -> driverId == null || driverId.equals(a.driverId())).forEach(alertRows::add);
        }
        alertRows.sort(Comparator.comparing(AlertRow::alarmTime));

        // 4. trips with their stops and the alerts raised during each one
        Map<Long, List<StopDto>> stops = stops(tenantId, tripRows.stream().map(TripRow::id).toList());
        List<JourneyTrip> trips = tripRows.stream()
                .map(t -> journeyTrip(t, stops.getOrDefault(t.id(), List.of()),
                        alertRows.stream().filter(t::contains).toList(), idleLitresPerHour))
                .toList();
        int alertsDuringTrips = (int) alertRows.stream().filter(a -> tripRows.stream().anyMatch(t -> t.contains(a))).count();

        // 5. drivers in scope
        Set<Long> driverIds = new LinkedHashSet<>();
        Map<Long, String> driverNames = new LinkedHashMap<>();
        if (driverId != null) {
            driverIds.add(driverId);
        } else {
            tripRows.stream().filter(t -> t.driverId() != null).forEach(t -> {
                driverIds.add(t.driverId());
                driverNames.putIfAbsent(t.driverId(), t.driverName());
            });
            driverRepo.assignmentsOfDevice(tenantId, deviceId).stream()
                    .filter(a -> overlaps(a.assignedFrom(), a.assignedTo(), range))
                    .forEach(a -> {
                        driverIds.add(a.driverId());
                        driverNames.putIfAbsent(a.driverId(), a.driverName());
                    });
            alertRows.stream().filter(a -> a.driverId() != null).forEach(a -> {
                driverIds.add(a.driverId());
                driverNames.putIfAbsent(a.driverId(), a.driverName());
            });
        }
        List<DriverReport> drivers = driverIds.stream()
                .map(id -> driverReport(tenantId, id, driverNames.get(id), deviceId, range,
                        tripRows.stream().filter(t -> id.equals(t.driverId())).toList(),
                        alertRows.stream().filter(a -> id.equals(a.driverId())).toList()))
                .toList();

        return new JourneyReportDto(Times.now(), range.from(), range.to(),
                new Scope(deviceId, driverId, idleLitresPerHour, includeAlertItems),
                summary(tripRows, alertRows, alertsDuringTrips, idleLitresPerHour),
                vehicles, drivers,
                mileage(tenantId, range, vehicles, tripRows, alertRows),
                trips, tripsTruncated,
                alertReport(alertRows, alertsDuringTrips, alertsTruncated, includeAlertItems),
                dispatches(tenantId, range, deviceIds, deviceId, driverId),
                geofences(tenantId, range, deviceIds),
                deviceIds.stream().flatMap(id -> maintenanceService.upcoming(tenantId, MAINTENANCE_WITHIN_DAYS,
                        MAINTENANCE_WITHIN_KM, id).stream()).toList());
    }

    // ---- trips ---------------------------------------------------------------------------------------

    private List<TripRow> trips(long tenantId, TimeRanges.Range range, Long deviceId, Long driverId) {
        MapSqlParameterSource p = params(tenantId, range).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("driverId", driverId, Types.BIGINT).addValue("limit", MAX_TRIPS + 1);
        return jdbc.queryForList("""
                SELECT tr.id, tr.device_id, d.name AS device_name, d.terminal_no,
                       COALESCE(tr.driver_id, ad.driver_id) AS driver_id, r.name AS driver_name,
                       tr.start_time, tr.end_time, tr.start_lat, tr.start_lon, tr.end_lat, tr.end_lon, tr.distance_km,
                       tr.driving_seconds, tr.idle_seconds, tr.max_speed_kmh, tr.avg_speed_kmh, tr.stop_count,
                       ps.mileage_km AS odo_start, pe.mileage_km AS odo_end,
                       ds.id AS dispatch_id, ds.title AS dispatch_title, ds.origin, ds.destination,
                       ds.status AS dispatch_status, ds.scheduled_start, ds.scheduled_end
                FROM dbo.trips tr
                JOIN dbo.devices d ON d.id = tr.device_id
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
                OUTER APPLY (SELECT TOP 1 s.id, s.title, s.origin, s.destination, s.status, s.scheduled_start, s.scheduled_end
                             FROM dbo.dispatches s
                             WHERE s.tenant_id = tr.tenant_id AND s.device_id = tr.device_id
                               AND s.status NOT IN ('CANCELLED', 'DECLINED')
                               AND COALESCE(s.started_at, s.scheduled_start) <= COALESCE(tr.end_time, SYSUTCDATETIME())
                               AND COALESCE(s.completed_at, s.scheduled_end) >= tr.start_time
                             ORDER BY ABS(DATEDIFF(SECOND, COALESCE(s.started_at, s.scheduled_start), tr.start_time))) ds
                WHERE (:tenantId = 0 OR tr.tenant_id = :tenantId) AND tr.start_time >= :from AND tr.start_time < :to
                  AND (:deviceId IS NULL OR tr.device_id = :deviceId)
                  AND (:driverId IS NULL OR COALESCE(tr.driver_id, ad.driver_id) = :driverId)
                ORDER BY tr.start_time, tr.id
                OFFSET 0 ROWS FETCH NEXT :limit ROWS ONLY
                """, p).stream().map(r -> new TripRow(Rows.id(r, "id"), Rows.id(r, "device_id"),
                Rows.str(r, "device_name"), Rows.str(r, "terminal_no"), Rows.lng(r, "driver_id"),
                Rows.str(r, "driver_name"), Rows.instant(r, "start_time"), Rows.instant(r, "end_time"),
                Rows.dbl(r, "start_lat"), Rows.dbl(r, "start_lon"), Rows.dbl(r, "end_lat"), Rows.dbl(r, "end_lon"),
                nz(Rows.decimal(r, "distance_km")), Rows.count(r, "driving_seconds"), Rows.count(r, "idle_seconds"),
                Rows.flt(r, "max_speed_kmh"), Rows.flt(r, "avg_speed_kmh"), Rows.count(r, "stop_count"),
                Rows.decimal(r, "odo_start"), Rows.decimal(r, "odo_end"),
                Rows.lng(r, "dispatch_id") == null ? null : new TripDispatch(Rows.id(r, "dispatch_id"),
                        Rows.str(r, "dispatch_title"), Rows.str(r, "origin"), Rows.str(r, "destination"),
                        Rows.str(r, "dispatch_status"), Rows.instant(r, "scheduled_start"),
                        Rows.instant(r, "scheduled_end")))).toList();
    }

    private Map<Long, List<StopDto>> stops(long tenantId, List<Long> tripIds) {
        if (tripIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<StopDto>> result = new LinkedHashMap<>();
        jdbc.queryForList("""
                SELECT id, trip_id, stop_type, start_time, end_time, lat, lon, address FROM dbo.trip_stops
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND trip_id IN (:ids) ORDER BY trip_id, start_time
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("ids", tripIds))
                .forEach(r -> result.computeIfAbsent(Rows.id(r, "trip_id"), k -> new ArrayList<>())
                        .add(new StopDto(Rows.id(r, "id"), Rows.str(r, "stop_type"), Rows.instant(r, "start_time"),
                                Rows.instant(r, "end_time"), Rows.dbl(r, "lat"), Rows.dbl(r, "lon"),
                                Rows.str(r, "address"))));
        return result;
    }

    private static JourneyTrip journeyTrip(TripRow t, List<StopDto> stops, List<AlertRow> alerts, double litresPerHour) {
        List<AlertRow> safety = safety(alerts);
        int penalty = safety.stream().mapToInt(JourneyReportService::penalty).sum();
        BigDecimal score = SafetyService.score(penalty, t.distanceKm());
        TripDispatch ds = t.dispatch();
        return new JourneyTrip(t.id(), t.deviceId(), t.deviceName(), t.terminalNo(), t.driverId(), t.driverName(),
                t.start(), t.end(), t.end() == null,
                new Place(t.startLat(), t.startLon(), ds == null ? null : ds.origin()),
                new Place(t.endLat(), t.endLon(), ds == null ? null : ds.destination()),
                t.distanceKm(), Duration.between(t.start(), t.endOrNow()).getSeconds(), t.drivingSeconds(),
                t.idleSeconds(), t.maxSpeed(), t.avgSpeed(), t.odoStart(), t.odoEnd(),
                fuel(t.idleSeconds(), litresPerHour), ds, Math.max(t.stopCount(), stops.size()), stops,
                alerts.size(), (int) safety.stream().filter(a -> a.severity() == 1).count(), penalty, score,
                SafetyService.grade(score), alerts);
    }

    // ---- vehicles ------------------------------------------------------------------------------------

    private void requireDevice(long tenantId, long deviceId) {
        Integer n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM dbo.devices WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id
                """, Map.of("tenantId", tenantId, "id", deviceId), Integer.class);
        if (n == null || n == 0) {
            throw ApiException.notFound("Device");
        }
    }

    private VehicleInfo vehicle(long tenantId, long deviceId) {
        return jdbc.queryForList("""
                SELECT d.id, d.name, d.terminal_no, d.sim_number, d.plate_color, d.group_id, g.name AS group_name,
                       m.name AS model_name, d.camera_count, d.activated_at, d.expires_at, d.insurance_due_at,
                       d.maintenance_due_at, d.driver_name, d.driver_phone, d.driving_license, d.driver_card,
                       v.id AS vehicle_id, v.vehicle_number, v.vehicle_type, v.make, v.model, v.year_of_manufacture,
                       v.color, v.passenger_capacity, v.status AS vehicle_status,
                       s.status_code, s.device_time, s.lat, s.lon, s.speed_kmh, s.mileage_km, s.battery_pct, s.active_alarm
                FROM dbo.devices d
                LEFT JOIN dbo.device_groups g ON g.id = d.group_id
                LEFT JOIN dbo.device_models m ON m.id = d.model_id
                LEFT JOIN dbo.vehicles v ON v.id = d.vehicle_id AND v.tenant_id = d.tenant_id
                LEFT JOIN dbo.device_latest_state s ON s.device_id = d.id
                WHERE (:tenantId = 0 OR d.tenant_id = :tenantId) AND d.id = :id
                """, Map.of("tenantId", tenantId, "id", deviceId)).stream().map(r -> new VehicleInfo(
                Rows.id(r, "id"), Rows.str(r, "name"), Rows.str(r, "terminal_no"), Rows.str(r, "sim_number"),
                Rows.str(r, "plate_color"), Rows.lng(r, "group_id"), Rows.str(r, "group_name"),
                Rows.str(r, "model_name"), shortOr0(Rows.small(r, "camera_count")), Rows.instant(r, "activated_at"),
                Rows.instant(r, "expires_at"), Rows.instant(r, "insurance_due_at"), Rows.instant(r, "maintenance_due_at"),
                Rows.lng(r, "vehicle_id") == null ? null : new RegisteredVehicle(Rows.id(r, "vehicle_id"),
                        Rows.str(r, "vehicle_number"), Rows.str(r, "vehicle_type"), Rows.str(r, "make"),
                        Rows.str(r, "model"), Rows.small(r, "year_of_manufacture"), Rows.str(r, "color"),
                        Rows.small(r, "passenger_capacity"), Rows.str(r, "vehicle_status")),
                Rows.str(r, "driver_name") == null && Rows.str(r, "driving_license") == null ? null
                        : new VendorDriver(Rows.str(r, "driver_name"), Rows.str(r, "driver_phone"),
                        Rows.str(r, "driving_license"), Rows.str(r, "driver_card")),
                new LiveState(status(Rows.small(r, "status_code")), Rows.instant(r, "device_time"), Rows.dbl(r, "lat"),
                        Rows.dbl(r, "lon"), Rows.flt(r, "speed_kmh"), Rows.decimal(r, "mileage_km"),
                        Rows.small(r, "battery_pct"), Rows.str(r, "active_alarm"))))
                .findFirst().orElse(null);
    }

    private static String status(Short code) {
        if (code == null) {
            return "NEVER_ONLINE";
        }
        return switch (code) {
            case 0 -> "OFFLINE";
            case 1 -> "DRIVING";
            case 2 -> "PARKED";
            default -> "NEVER_ONLINE";
        };
    }

    // ---- drivers -------------------------------------------------------------------------------------

    private DriverReport driverReport(long tenantId, long driverId, String fallbackName, Long deviceId,
                                      TimeRanges.Range range, List<TripRow> trips, List<AlertRow> alerts) {
        DriverDto profile = driverRepo.findActive(tenantId, driverId).map(r -> driverService.get(tenantId, driverId))
                .orElse(null);
        List<AssignmentDto> assignments = driverRepo.assignmentsOfDriver(tenantId, driverId).stream()
                .filter(a -> overlaps(a.assignedFrom(), a.assignedTo(), range))
                .filter(a -> deviceId == null || a.deviceId() == deviceId)
                .map(AssignmentDto::of).toList();
        WorkSummary hours = workforce.workingHours(tenantId, driverId, range.from(), range.to()).summary();
        return new DriverReport(driverId, profile != null ? profile.name() : fallbackName, profile, assignments,
                performance(trips, alerts), hours);
    }

    private static Performance performance(List<TripRow> trips, List<AlertRow> alerts) {
        BigDecimal km = trips.stream().map(TripRow::distanceKm).reduce(BigDecimal.ZERO, BigDecimal::add);
        long driving = trips.stream().mapToLong(TripRow::drivingSeconds).sum();
        long idle = trips.stream().mapToLong(TripRow::idleSeconds).sum();
        List<AlertRow> safety = safety(alerts);
        int penalty = safety.stream().mapToInt(JourneyReportService::penalty).sum();
        BigDecimal score = SafetyService.score(penalty, km);
        String grade = SafetyService.grade(score);
        return new Performance(trips.size(), km, driving, idle, percent(idle, driving + idle), maxSpeed(trips),
                avgSpeed(km, driving), safety.size(), (int) safety.stream().filter(a -> a.severity() == 1).count(),
                (int) safety.stream().filter(JourneyReportService::open).count(),
                (int) safety.stream().filter(a -> "FALSE_POSITIVE".equals(a.handlingOutcome())).count(), penalty,
                km.signum() == 0 ? null : round1(safety.size() * 100.0 / km.doubleValue()), score, grade,
                rating(grade), bySeverity(safety), byType(safety));
    }

    // ---- summary / mileage ---------------------------------------------------------------------------

    private static JourneySummary summary(List<TripRow> trips, List<AlertRow> alerts, int duringTrips,
                                          double litresPerHour) {
        BigDecimal km = trips.stream().map(TripRow::distanceKm).reduce(BigDecimal.ZERO, BigDecimal::add);
        long duration = trips.stream().mapToLong(t -> Duration.between(t.start(), t.endOrNow()).getSeconds()).sum();
        long driving = trips.stream().mapToLong(TripRow::drivingSeconds).sum();
        long idle = trips.stream().mapToLong(TripRow::idleSeconds).sum();
        int open = (int) trips.stream().filter(t -> t.end() == null).count();
        List<AlertRow> safety = safety(alerts);
        BigDecimal score = SafetyService.score(safety.stream().mapToInt(JourneyReportService::penalty).sum(), km);
        String grade = SafetyService.grade(score);
        return new JourneySummary(trips.size(), trips.size() - open, open, km, duration, driving, idle,
                percent(idle, driving + idle),
                trips.isEmpty() ? BigDecimal.ZERO : km.divide(BigDecimal.valueOf(trips.size()), 3, RoundingMode.HALF_UP),
                trips.isEmpty() ? 0 : duration / trips.size(), maxSpeed(trips), avgSpeed(km, driving),
                trips.stream().mapToInt(TripRow::stopCount).sum(), alerts.size(), duringTrips,
                (int) safety.stream().filter(a -> a.severity() == 1).count(), fuel(idle, litresPerHour), score, grade,
                rating(grade));
    }

    private MileageReport mileage(long tenantId, TimeRanges.Range range, List<VehicleInfo> vehicles,
                                  List<TripRow> trips, List<AlertRow> alerts) {
        List<VendorMileage> vendor = new ArrayList<>();
        List<VehicleMileage> perVehicle = new ArrayList<>();
        LocalDate firstDay = LocalDate.ofInstant(range.from(), ZoneOffset.UTC);
        LocalDate lastDay = LocalDate.ofInstant(range.to().minusMillis(1), ZoneOffset.UTC);
        for (VehicleInfo v : vehicles) {
            MapSqlParameterSource p = params(tenantId, range).addValue("deviceId", v.deviceId());
            Map<String, Object> odo = jdbc.queryForMap("""
                    SELECT (SELECT TOP 1 mileage_km FROM dbo.device_positions WHERE device_id = :deviceId
                              AND device_time >= :from AND device_time < :to AND mileage_km IS NOT NULL ORDER BY device_time) AS odo_start,
                           (SELECT TOP 1 mileage_km FROM dbo.device_positions WHERE device_id = :deviceId
                              AND device_time >= :from AND device_time < :to AND mileage_km IS NOT NULL ORDER BY device_time DESC) AS odo_end
                    """, p);
            List<VendorMileage> rows = jdbc.queryForList("""
                    SELECT device_id, period_start, period_end, distance_km, start_mileage_km, end_mileage_km
                    FROM dbo.device_mileage_reports
                    WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :deviceId
                      AND period_start >= :firstDay AND period_end <= :lastDay
                    ORDER BY period_start
                    """, p.addValue("firstDay", Rows.sqlDate(firstDay), Types.DATE)
                    .addValue("lastDay", Rows.sqlDate(lastDay), Types.DATE)).stream()
                    .map(r -> new VendorMileage(Rows.id(r, "device_id"), Rows.date(r, "period_start"),
                            Rows.date(r, "period_end"), Rows.decimal(r, "distance_km"),
                            Rows.decimal(r, "start_mileage_km"), Rows.decimal(r, "end_mileage_km"))).toList();
            vendor.addAll(rows);
            BigDecimal start = Rows.decimal(odo, "odo_start");
            BigDecimal end = Rows.decimal(odo, "odo_end");
            perVehicle.add(new VehicleMileage(v.deviceId(), v.deviceName(),
                    trips.stream().filter(t -> t.deviceId() == v.deviceId()).map(TripRow::distanceKm)
                            .reduce(BigDecimal.ZERO, BigDecimal::add),
                    start, end, start == null || end == null ? null : end.subtract(start).max(BigDecimal.ZERO),
                    v.live() == null ? null : v.live().odometerKm(),
                    rows.isEmpty() ? null : rows.stream().map(VendorMileage::distanceKm).filter(Objects::nonNull)
                            .reduce(BigDecimal.ZERO, BigDecimal::add)));
        }
        Map<LocalDate, List<TripRow>> tripsByDay = trips.stream()
                .collect(Collectors.groupingBy(t -> day(t.start()), TreeMap::new, Collectors.toList()));
        Map<LocalDate, Long> alertsByDay = alerts.stream()
                .collect(Collectors.groupingBy(a -> day(a.alarmTime()), Collectors.counting()));
        List<DayRow> daily = new ArrayList<>();
        for (LocalDate d = firstDay; !d.isAfter(lastDay); d = d.plusDays(1)) {
            List<TripRow> dayTrips = tripsByDay.getOrDefault(d, List.of());
            daily.add(new DayRow(d, dayTrips.size(),
                    dayTrips.stream().map(TripRow::distanceKm).reduce(BigDecimal.ZERO, BigDecimal::add),
                    dayTrips.stream().mapToLong(TripRow::drivingSeconds).sum(),
                    dayTrips.stream().mapToLong(TripRow::idleSeconds).sum(),
                    alertsByDay.getOrDefault(d, 0L).intValue()));
        }
        BigDecimal total = trips.stream().map(TripRow::distanceKm).reduce(BigDecimal.ZERO, BigDecimal::add);
        List<BigDecimal> odoDistances = perVehicle.stream().map(VehicleMileage::odometerDistanceKm)
                .filter(Objects::nonNull).toList();
        return new MileageReport(total,
                odoDistances.isEmpty() ? null : odoDistances.stream().reduce(BigDecimal.ZERO, BigDecimal::add),
                daily.isEmpty() ? BigDecimal.ZERO
                        : total.divide(BigDecimal.valueOf(daily.size()), 3, RoundingMode.HALF_UP),
                perVehicle, daily, vendor);
    }

    // ---- alerts / dispatches / geofences --------------------------------------------------------------

    private static AlertReport alertReport(List<AlertRow> alerts, int duringTrips, boolean truncated,
                                           boolean includeItems) {
        double avgMinutes = alerts.stream().filter(a -> a.handledAt() != null)
                .mapToLong(a -> Duration.between(a.alarmTime(), a.handledAt()).getSeconds())
                .average().orElse(Double.NaN) / 60;
        List<Count> byHour = alerts.stream()
                .collect(Collectors.groupingBy(a -> a.alarmTime().atZone(ZoneOffset.UTC).getHour(), TreeMap::new,
                        Collectors.counting()))
                .entrySet().stream().map(e -> new Count(String.valueOf(e.getKey()),
                        String.format("%02d:00", e.getKey()), e.getValue().intValue())).toList();
        List<Count> byOutcome = counts(alerts.stream().filter(a -> a.handlingOutcome() != null).toList(),
                AlertRow::handlingOutcome, AlertRow::handlingOutcome);
        List<AlertRow> items = includeItems ? alerts.stream()
                .sorted(Comparator.comparing(AlertRow::alarmTime).reversed()).limit(MAX_ALERT_ITEMS).toList() : List.of();
        return new AlertReport(alerts.size(), (int) alerts.stream().filter(JourneyReportService::open).count(),
                (int) alerts.stream().filter(a -> "RESOLVED".equals(a.handlingStatus())).count(),
                (int) alerts.stream().filter(a -> "DISMISSED".equals(a.handlingStatus())).count(),
                (int) alerts.stream().filter(a -> "FALSE_POSITIVE".equals(a.handlingOutcome())).count(),
                (int) alerts.stream().filter(a -> "AI".equals(a.kind())).count(),
                (int) alerts.stream().filter(a -> "ROUTINE".equals(a.kind())).count(),
                (int) alerts.stream().filter(a -> a.severity() == 1).count(), duringTrips, alerts.size() - duringTrips,
                Double.isNaN(avgMinutes) ? null : round1(avgMinutes), bySeverity(alerts), byType(alerts), byHour,
                byOutcome, truncated || (includeItems && alerts.size() > MAX_ALERT_ITEMS), items);
    }

    private DispatchReport dispatches(long tenantId, TimeRanges.Range range, Set<Long> deviceIds, Long deviceId,
                                      Long driverId) {
        List<DispatchRepository.Row> rows = new ArrayList<>();
        boolean truncated = false;
        if (driverId != null) {
            var page = dispatchService.list(tenantId, range.from(), range.to(), null, driverId, deviceId, 1, MAX_DISPATCHES);
            rows.addAll(page.getContent());
            truncated = page.getTotalElements() > MAX_DISPATCHES;
        } else {
            for (long id : deviceIds) {
                var page = dispatchService.list(tenantId, range.from(), range.to(), null, null, id, 1, MAX_DISPATCHES);
                rows.addAll(page.getContent());
                truncated |= page.getTotalElements() > MAX_DISPATCHES;
            }
        }
        rows.sort(Comparator.comparing(DispatchRepository.Row::scheduledStart));
        Map<String, Integer> byStatus = new TreeMap<>();
        rows.forEach(r -> byStatus.merge(r.status(), 1, Integer::sum));
        int late = (int) rows.stream().filter(r -> r.startedAt() != null
                && r.startedAt().isAfter(r.scheduledStart().plus(LATE_START_TOLERANCE))).count();
        return new DispatchReport(rows.size(), byStatus, byStatus.getOrDefault("COMPLETED", 0),
                byStatus.getOrDefault("CANCELLED", 0), byStatus.getOrDefault("DECLINED", 0), late, truncated, rows);
    }

    private GeofenceReport geofences(long tenantId, TimeRanges.Range range, Set<Long> deviceIds) {
        List<GeofenceEventDto> events = new ArrayList<>();
        Map<String, Integer> byType = new TreeMap<>();
        long total = 0;
        for (long id : deviceIds) {
            var page = geofenceEvents.search(tenantId, range.from(), range.to(), null, id, null, 1, MAX_GEOFENCE_EVENTS);
            events.addAll(page.getContent());
            total += page.getTotalElements();
            geofenceEvents.summary(tenantId, range.from(), range.to(), null, id).byType()
                    .forEach((k, v) -> byType.merge(k, v, Integer::sum));
        }
        events.sort(Comparator.comparing(GeofenceEventDto::eventTime).reversed());
        List<GeofenceEventDto> limited = events.stream().limit(MAX_GEOFENCE_EVENTS).toList();
        return new GeofenceReport((int) total, byType, total > limited.size(), limited);
    }

    // ---- helpers -------------------------------------------------------------------------------------

    private static List<AlertRow> safety(List<AlertRow> alerts) {
        return alerts.stream().filter(a -> a.alarmTypeId() != AlertSql.PASSENGER_COUNT_MISMATCH).toList();
    }

    /** Same points as {@link AlertSql#PENALTY}. */
    static int penalty(AlertRow a) {
        return switch (a.severity()) {
            case 1 -> 10;
            case 2 -> 5;
            case 3 -> 2;
            default -> 1;
        };
    }

    private static boolean open(AlertRow a) {
        return Set.of("NEW", "ACKNOWLEDGED", "IN_PROGRESS").contains(a.handlingStatus());
    }

    private static List<Count> bySeverity(List<AlertRow> alerts) {
        return alerts.stream().collect(Collectors.groupingBy(AlertRow::severity, TreeMap::new, Collectors.counting()))
                .entrySet().stream().map(e -> new Count(String.valueOf(e.getKey()), severityLabel(e.getKey()),
                        e.getValue().intValue())).toList();
    }

    private static List<Count> byType(List<AlertRow> alerts) {
        return counts(alerts, a -> String.valueOf(a.alarmTypeId()), AlertRow::alarmName);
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

    private static String rating(String grade) {
        return switch (grade) {
            case "A" -> "Excellent";
            case "B" -> "Good";
            case "C" -> "Average";
            default -> "Poor";
        };
    }

    private static boolean overlaps(Instant from, Instant to, TimeRanges.Range range) {
        return from.isBefore(range.to()) && (to == null || to.isAfter(range.from()));
    }

    private static Float maxSpeed(List<TripRow> trips) {
        return trips.stream().map(TripRow::maxSpeed).filter(Objects::nonNull).max(Float::compare).orElse(null);
    }

    /** Distance over driving time (km/h); null without driving time. */
    private static Double avgSpeed(BigDecimal km, long drivingSeconds) {
        return drivingSeconds <= 0 ? null : round1(km.doubleValue() * 3600 / drivingSeconds);
    }

    private static BigDecimal fuel(long idleSeconds, double litresPerHour) {
        return BigDecimal.valueOf(idleSeconds * litresPerHour / 3600).setScale(2, RoundingMode.HALF_UP);
    }

    private static double percent(long part, long whole) {
        return whole <= 0 ? 0 : round1(part * 100.0 / whole);
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    private static LocalDate day(Instant t) {
        return LocalDate.ofInstant(t, ZoneOffset.UTC);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static short shortOr0(Short v) {
        return v == null ? 0 : v;
    }

    private static MapSqlParameterSource params(long tenantId, TimeRanges.Range range) {
        return new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(range.from()), Types.TIMESTAMP)
                .addValue("to", Times.utc(range.to()), Types.TIMESTAMP);
    }
}
