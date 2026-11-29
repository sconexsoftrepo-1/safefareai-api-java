package com.safefare.fleet.report;

import com.safefare.fleet.alert.AlertRepository;
import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.alert.AlertRepository.EvidenceRow;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.dispatch.DispatchGpsProperties;
import com.safefare.fleet.dispatch.DispatchRepository;
import com.safefare.fleet.dispatch.DispatchRepository.Row;
import com.safefare.fleet.monitor.TelemetryRepository;
import com.safefare.fleet.monitor.TelemetryRepository.PositionRow;
import com.safefare.fleet.report.TripReportService.AlcoholCheck;
import com.safefare.fleet.report.TripReportService.AlertSection;
import com.safefare.fleet.report.TripReportService.Checklist;
import com.safefare.fleet.report.TripReportService.DriverSection;
import com.safefare.fleet.report.TripReportService.GeofenceSection;
import com.safefare.fleet.report.TripReportService.LocationSection;
import com.safefare.fleet.report.TripReportService.MediaItem;
import com.safefare.fleet.report.TripReportService.MileageSection;
import com.safefare.fleet.report.TripReportService.Options;
import com.safefare.fleet.report.TripReportService.PassengerSection;
import com.safefare.fleet.report.TripReportService.Place;
import com.safefare.fleet.report.TripReportService.RoutePoint;
import com.safefare.fleet.report.TripReportService.SafetySection;
import com.safefare.fleet.report.TripReportService.SpeedSection;
import com.safefare.fleet.report.TripReportService.TimelineEvent;
import com.safefare.fleet.report.TripReportService.TripInfo;
import com.safefare.fleet.report.TripReportService.VehicleSection;
import com.safefare.fleet.report.TripReportService.VideoFile;
import com.safefare.fleet.safety.SafetyService;
import com.safefare.fleet.trip.TripService.StopDto;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Dispatch-level (Master Trip) report: the whole journey of one dispatch from its start to its completion, across
 * every GPS trip TripBuilder cut it into. The dispatch is the master trip (masterTripId = dispatch id). Sections are
 * built with the same code as GET /reports/trips/{tripId} (TripReportService), over the journey window instead of one
 * GPS trip; that endpoint itself is not changed.
 * <p>
 * Journey window: start = GPS departure (system_started_at), else the driver's start, else started_at, else the
 * scheduled start (not started yet); end = GPS arrival, else the driver's completion, else completed_at, else now
 * (in progress) or the scheduled end (not started). Totals are calculated from the stored GPS points in the window.
 */
@Service
public class MasterTripReportService {

    static final Duration LIST_DEFAULT_RANGE = Duration.ofDays(7);
    static final Duration LIST_MAX_RANGE = Duration.ofDays(92);
    /** GPS trips this close to the window still belong to the journey (same pad as the GPS linking job). */
    static final Duration TRIP_PAD = Duration.ofMinutes(2);

    // ---- response -----------------------------------------------------------------------------------

    /** Planned origin / destination: text from the dispatch, coordinates and zone radius when set. */
    public record PlannedPlace(String label, Double lat, Double lon, Integer radiusM) {
    }

    public record MasterTripInfo(long masterTripId, long dispatchId, String title, String status, String gpsStatus,
                                 Instant gpsCheckedAt, boolean gpsAutomation, boolean started, boolean inProgress,
                                 PlannedPlace origin, PlannedPlace destination, String routeNotes) {
    }

    /**
     * Scheduled, driver-recorded and GPS-detected times, kept separately. startedAt / completedAt: the first start /
     * completion (compatible with the dispatch API). windowStart / windowEnd: the journey window the report uses;
     * source GPS, DRIVER, DISPATCH (started_at / completed_at only), SCHEDULE (not started) or OPEN (in progress).
     */
    public record JourneyTimes(Instant reportingTime, Instant scheduledStart, Instant scheduledEnd,
                               Instant driverStartedAt, Instant systemStartedAt, String startMethod, Instant startedAt,
                               Instant driverCompletedAt, Instant systemCompletedAt, String completionMethod,
                               Instant completedAt, Instant windowStart, String windowStartSource, Instant windowEnd,
                               String windowEndSource, Long startDelaySeconds, Long endDelaySeconds) {
    }

    /**
     * One GPS trip of the journey (open it with GET /reports/trips/{tripId}). overlapStart / overlapEnd: the part inside
     * the journey window; coverage FULL or PARTIAL. linkedDispatchId: dbo.trips.dispatch_id (another dispatch when the
     * GPS trip spans two back-to-back dispatches).
     */
    public record GpsTripRef(long tripId, Instant startTime, Instant endTime, boolean inProgress, Instant overlapStart,
                             Instant overlapEnd, String coverage, BigDecimal distanceKm, int drivingSeconds,
                             int idleSeconds, Float maxSpeedKmh, Long driverId, String driverName,
                             Long linkedDispatchId) {
    }

    /** Time between two GPS trips of the journey (the vehicle stood still or sent no GPS). */
    public record Gap(Instant from, Instant to, long seconds, Double lat, Double lon) {
    }

    /**
     * Journey totals from the stored GPS points in the window: distanceKm (each point once, GPS jumps ignored),
     * drivingSeconds / idleSeconds (steps up to the GPS gap limit), gapSeconds (GPS loss), odometer readings.
     */
    public record Totals(BigDecimal distanceKm, BigDecimal odometerStartKm, BigDecimal odometerEndKm,
                         BigDecimal odometerDistanceKm, long durationSeconds, long drivingSeconds, long idleSeconds,
                         long gapSeconds, double idlePercent, Float maxSpeedKmh, Float avgSpeedKmh,
                         Double avgMovingSpeedKmh, int pointCount, boolean pointsTruncated, int gpsTripCount,
                         int gapCount, BigDecimal estimatedIdleFuelLitres) {
    }

    public record MasterTripReportDto(Instant generatedAt, Options options, MasterTripInfo masterTrip,
                                      JourneyTimes times, Totals totals, List<GpsTripRef> gpsTrips, List<Gap> gaps,
                                      VehicleSection vehicle, DriverSection driver, LocationSection locations,
                                      MileageSection mileage, SpeedSection speed, SafetySection safety,
                                      AlertSection alerts, AlertSection alarms, AlertSection platformAlerts,
                                      GeofenceSection geofences, PassengerSection passengers,
                                      List<AlcoholCheck> alcoholChecks, Checklist checklist, List<MediaItem> media,
                                      List<VideoFile> videoFiles, List<TimelineEvent> timeline) {
    }

    /** One master trip in the list. */
    public record MasterTripRow(long masterTripId, String title, String status, String gpsStatus, long deviceId,
                                String deviceName, long driverId, String driverName, String origin, String destination,
                                Instant scheduledStart, Instant scheduledEnd, Instant driverStartedAt,
                                Instant systemStartedAt, String startMethod, Instant startedAt,
                                Instant driverCompletedAt, Instant systemCompletedAt, String completionMethod,
                                Instant completedAt, int gpsTripCount) {
    }

    public record ListFilter(Instant from, Instant to, Long driverId, Long deviceId, String status, String startMethod,
                             String completionMethod, int pageNumber, int pageSize) {
    }

    // -------------------------------------------------------------------------------------------------

    private final DispatchRepository dispatches;
    private final TripReportService trips;
    private final TelemetryRepository telemetry;
    private final AlertRepository alertRepo;
    private final NamedParameterJdbcTemplate jdbc;
    private final DispatchGpsProperties gps;

    public MasterTripReportService(DispatchRepository dispatches, TripReportService trips, TelemetryRepository telemetry,
                                   AlertRepository alertRepo, NamedParameterJdbcTemplate jdbc,
                                   DispatchGpsProperties gps) {
        this.dispatches = dispatches;
        this.trips = trips;
        this.telemetry = telemetry;
        this.alertRepo = alertRepo;
        this.jdbc = jdbc;
        this.gps = gps;
    }

    // ---- detail -------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public MasterTripReportDto detail(long tenantId, long masterTripId, Options options) {
        Row d = dispatches.find(tenantId, masterTripId).orElseThrow(() -> ApiException.notFound("Master trip"));
        long tenant = d.tenantId();
        long deviceId = d.deviceId();
        Instant now = Times.now();

        // journey window
        Instant start;
        String startSource;
        if (d.systemStartedAt() != null) {
            start = d.systemStartedAt();
            startSource = "GPS";
        } else if (d.driverStartedAt() != null) {
            start = d.driverStartedAt();
            startSource = "DRIVER";
        } else if (d.startedAt() != null) {
            start = d.startedAt();
            startSource = "DISPATCH";
        } else {
            start = d.scheduledStart();
            startSource = "SCHEDULE";
        }
        Instant endTime;
        String endSource;
        if (d.systemCompletedAt() != null) {
            endTime = d.systemCompletedAt();
            endSource = "GPS";
        } else if (d.driverCompletedAt() != null) {
            endTime = d.driverCompletedAt();
            endSource = "DRIVER";
        } else if (d.completedAt() != null) {
            endTime = d.completedAt();
            endSource = "DISPATCH";
        } else if ("IN_PROGRESS".equals(d.status())) {
            endTime = null;
            endSource = "OPEN";
        } else {
            endTime = d.scheduledEnd();
            endSource = "SCHEDULE";
        }
        Instant end = endTime == null ? now : endTime;
        if (end.isBefore(start)) {
            end = start;
        }
        Instant endExclusive = end.plusMillis(1);

        // vehicle and driver
        Map<String, Object> dev = trips.device(tenant, deviceId);
        VehicleSection vehicle = TripReportService.vehicle(dev);
        DriverSection driver = trips.driver(tenant, d.driverId(), d.driverName(), "DISPATCH", dev, deviceId, start, end);

        // GPS trips and the gaps between them
        List<GpsTripRef> gpsTrips = gpsTrips(tenant, d.id(), deviceId, start, end, now);
        List<Gap> gaps = new ArrayList<>();
        List<StopDto> stops = new ArrayList<>();
        for (int i = 1; i < gpsTrips.size(); i++) {
            GpsTripRef a = gpsTrips.get(i - 1);
            GpsTripRef b = gpsTrips.get(i);
            if (a.overlapEnd() != null && b.overlapStart().isAfter(a.overlapEnd())) {
                PositionRow at = telemetry.positions(tenant, deviceId, a.overlapEnd(), a.overlapEnd().plusSeconds(60), 1)
                        .stream().findFirst().orElse(null);
                Double lat = at == null ? null : at.lat();
                Double lon = at == null ? null : at.lon();
                gaps.add(new Gap(a.overlapEnd(), b.overlapStart(),
                        Duration.between(a.overlapEnd(), b.overlapStart()).getSeconds(), lat, lon));
                stops.add(new StopDto(a.tripId(), "PARKING", a.overlapEnd(), b.overlapStart(), lat, lon, null));
            }
        }
        for (GpsTripRef t : gpsTrips) {
            stops.addAll(trips.stops(tenant, t.tripId()));
        }
        stops.sort(Comparator.comparing(StopDto::startTime));

        // route and totals from the stored points of the whole window
        List<PositionRow> positions = telemetry.positions(tenant, deviceId, start, endExclusive,
                TripReportService.MAX_ANALYSED_POINTS + 1);
        boolean truncated = positions.size() > TripReportService.MAX_ANALYSED_POINTS;
        if (truncated) {
            positions = positions.subList(0, TripReportService.MAX_ANALYSED_POINTS);
        }
        MasterTripTotals.Totals t = MasterTripTotals.compute(positions, gps.movingKmh(), gps.maxPositionGap());
        BigDecimal km = t.distanceKm();
        long duration = Duration.between(start, end).getSeconds();
        Totals totals = new Totals(km, t.odometerStartKm(), t.odometerEndKm(),
                TripReportService.odoDistance(t.odometerStartKm(), t.odometerEndKm()), duration, t.drivingSeconds(),
                t.idleSeconds(), t.gapSeconds(), TripReportService.percent(t.idleSeconds(), t.drivingSeconds() + t.idleSeconds()),
                t.maxSpeedKmh(), t.avgSpeedKmh(), t.avgMovingSpeedKmh(), t.pointCount(), truncated, gpsTrips.size(),
                gaps.size(), TripReportService.fuel(t.idleSeconds(), options.idleLitresPerHour()));

        Place from = new Place(t.startLat(), t.startLon(), d.origin());
        Place to = new Place(endTime == null ? null : t.endLat(), endTime == null ? null : t.endLon(), d.destination());
        List<RoutePoint> route = options.includeRoute()
                ? TripReportService.downsample(positions, options.maxRoutePoints()) : List.of();
        LocationSection locations = new LocationSection(from, to, stops, positions.size(), route.size(),
                truncated || (options.includeRoute() && route.size() < positions.size()),
                TripReportService.bounds(positions), route);
        int driving = (int) Math.min(Integer.MAX_VALUE, t.drivingSeconds());
        SpeedSection speed = TripReportService.speed(positions, km, driving, t.maxSpeedKmh(), t.avgSpeedKmh(),
                options.speedLimitKmh());
        MileageSection mileage = new MileageSection(km, t.odometerStartKm(), t.odometerEndKm(),
                totals.odometerDistanceKm(), TripReportService.gpsDistance(positions), Rows.decimal(dev, "mileage_km"),
                totals.estimatedIdleFuelLitres(),
                driving <= 0 ? null : TripReportService.round1(km.doubleValue() * 3600 / driving),
                trips.vendorMileage(tenant, deviceId, start, end));

        // alarms during the journey
        List<AlertRow> all = alertRepo.forDevice(tenant, deviceId, start, endExclusive, TripReportService.MAX_ALARMS + 1);
        boolean alarmsTruncated = all.size() > TripReportService.MAX_ALARMS;
        if (alarmsTruncated) {
            all = all.subList(0, TripReportService.MAX_ALARMS);
        }
        Map<Long, List<EvidenceRow>> evidence = options.includeEvidence() ? trips.evidence(tenant, all) : Map.of();
        List<AlertRow> platform = all.stream().filter(TripReportService::isPlatform).toList();
        List<AlertRow> safety = all.stream().filter(a -> !TripReportService.isPlatform(a)).toList();
        List<AlertRow> ai = safety.stream().filter(a -> !"ROUTINE".equals(a.kind())).toList();
        List<AlertRow> routine = safety.stream().filter(a -> "ROUTINE".equals(a.kind())).toList();
        int penalty = safety.stream().mapToInt(JourneyReportService::penalty).sum();
        BigDecimal score = SafetyService.score(penalty, km);
        String grade = SafetyService.grade(score);
        SafetySection safetySection = new SafetySection(safety.size(),
                (int) safety.stream().filter(a -> a.severity() == 1).count(), penalty,
                km.signum() == 0 ? null : TripReportService.round1(safety.size() * 100.0 / km.doubleValue()), score,
                grade, TripReportService.rating(grade));

        // other events
        GeofenceSection geofences = trips.geofences(tenant, deviceId, start, endExclusive);
        PassengerSection passengers = trips.passengers(tenant, deviceId, start, endExclusive, vehicle.passengerCapacity());
        List<AlcoholCheck> alcohol = trips.alcohol(tenant, deviceId, start.minus(TripReportService.CHECKLIST_LOOKBACK),
                endExclusive);
        Checklist checklist = trips.checklist(tenant, d.driverId(), deviceId, d.id(), start, end);
        List<MediaItem> media = trips.media(tenant, deviceId, start, endExclusive);
        List<VideoFile> videos = trips.videos(tenant, deviceId, start, end);

        JourneyTimes times = new JourneyTimes(d.reportingTime(), d.scheduledStart(), d.scheduledEnd(),
                d.driverStartedAt(), d.systemStartedAt(), d.startMethod(), d.startedAt(), d.driverCompletedAt(),
                d.systemCompletedAt(), d.completionMethod(), d.completedAt(), start, startSource, endTime, endSource,
                "SCHEDULE".equals(startSource) ? null : Duration.between(d.scheduledStart(), start).getSeconds(),
                endTime == null || "SCHEDULE".equals(endSource) ? null
                        : Duration.between(d.scheduledEnd(), endTime).getSeconds());
        MasterTripInfo info = new MasterTripInfo(d.id(), d.id(), d.title(), d.status(), d.gpsStatus(), d.gpsCheckedAt(),
                d.hasGpsPoints(), !"SCHEDULE".equals(startSource), "IN_PROGRESS".equals(d.status()),
                new PlannedPlace(d.origin(), d.originLat(), d.originLon(), radius(d.originLat(), d.originRadiusM())),
                new PlannedPlace(d.destination(), d.destinationLat(), d.destinationLon(),
                        radius(d.destinationLat(), d.destinationRadiusM())), d.routeNotes());

        TripInfo window = new TripInfo(d.id(), start, endTime, endTime == null, endTime == null ? "IN_PROGRESS" : "COMPLETED",
                duration, driving, (int) Math.min(Integer.MAX_VALUE, t.idleSeconds()), totals.idlePercent(),
                stops.size(), stops.size(), 0, 0, 0, d.createdAt());
        List<TimelineEvent> timeline = timeline(d, times, gpsTrips, gaps,
                TripReportService.timeline(window, from, to, stops, ai, routine, platform, geofences.events(),
                        speed.overspeeds(), passengers, alcohol, checklist, media));

        return new MasterTripReportDto(now, options, info, times, totals, gpsTrips, gaps, vehicle, driver, locations,
                mileage, speed, safetySection, TripReportService.alertSection(ai, evidence, alarmsTruncated),
                TripReportService.alertSection(routine, evidence, alarmsTruncated),
                TripReportService.alertSection(platform, evidence, alarmsTruncated), geofences, passengers, alcohol,
                checklist, media, videos, timeline);
    }

    /** GPS trips linked to the dispatch, plus unlinked / other-linked trips of the device overlapping the window. */
    private List<GpsTripRef> gpsTrips(long tenantId, long dispatchId, long deviceId, Instant start, Instant end,
                                      Instant now) {
        return jdbc.queryForList("""
                SELECT tr.id, tr.start_time, tr.end_time, tr.distance_km, tr.driving_seconds, tr.idle_seconds,
                       tr.max_speed_kmh, tr.driver_id, r.name AS driver_name, tr.dispatch_id
                FROM dbo.trips tr
                LEFT JOIN dbo.drivers r ON r.id = tr.driver_id
                WHERE tr.tenant_id = :tenantId
                  AND (tr.dispatch_id = :dispatchId
                       OR (tr.device_id = :deviceId AND tr.start_time < :to AND COALESCE(tr.end_time, :now) > :from))
                ORDER BY tr.start_time, tr.id
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("dispatchId", dispatchId)
                .addValue("deviceId", deviceId).addValue("from", Times.utc(start.minus(TRIP_PAD)), Types.TIMESTAMP)
                .addValue("to", Times.utc(end.plus(TRIP_PAD)), Types.TIMESTAMP)
                .addValue("now", Times.utc(now), Types.TIMESTAMP)).stream().map(r -> {
            Instant s = Rows.instant(r, "start_time");
            Instant e = Rows.instant(r, "end_time");
            Instant overlapStart = s.isBefore(start) ? start : s;
            Instant overlapEnd = e == null ? null : e.isAfter(end) ? end : e;
            boolean full = !s.isBefore(start.minus(TRIP_PAD)) && e != null && !e.isAfter(end.plus(TRIP_PAD));
            return new GpsTripRef(Rows.id(r, "id"), s, e, e == null, overlapStart, overlapEnd,
                    full ? "FULL" : "PARTIAL", Rows.decimal(r, "distance_km"), Rows.count(r, "driving_seconds"),
                    Rows.count(r, "idle_seconds"), Rows.flt(r, "max_speed_kmh"), Rows.lng(r, "driver_id"),
                    Rows.str(r, "driver_name"), Rows.lng(r, "dispatch_id"));
        }).toList();
    }

    /**
     * The trip report timeline (stops, alarms, geofences, overspeed, bus stops, alcohol, checklist, media) without its
     * single-trip start / end, plus the journey events: scheduled start / end, driver start / completion, GPS departure
     * / arrival, each GPS trip start / end and the gaps between them.
     */
    private static List<TimelineEvent> timeline(Row d, JourneyTimes times, List<GpsTripRef> gpsTrips, List<Gap> gaps,
                                                List<TimelineEvent> base) {
        List<TimelineEvent> out = new ArrayList<>(base.stream()
                .filter(e -> !Set.of("TRIP_START", "TRIP_END").contains(e.type())).toList());
        out.add(new TimelineEvent(d.scheduledStart(), "SCHEDULED_START", "Scheduled start", d.origin(), null,
                d.originLat(), d.originLon(), d.id()));
        out.add(new TimelineEvent(d.scheduledEnd(), "SCHEDULED_END", "Scheduled end", d.destination(), null,
                d.destinationLat(), d.destinationLon(), d.id()));
        add(out, times.driverStartedAt(), "DRIVER_START", "Driver started the trip", null, d);
        add(out, times.systemStartedAt(), "GPS_DEPARTURE", "Vehicle left the origin (GPS)", d.origin(), d);
        add(out, times.systemCompletedAt(), "GPS_ARRIVAL", "Vehicle reached the destination (GPS)", d.destination(), d);
        add(out, times.driverCompletedAt(), "DRIVER_COMPLETE", "Driver completed the trip", null, d);
        for (GpsTripRef t : gpsTrips) {
            out.add(new TimelineEvent(t.startTime(), "GPS_TRIP_START", "GPS trip started",
                    "Trip #" + t.tripId(), null, null, null, t.tripId()));
            if (t.endTime() != null) {
                out.add(new TimelineEvent(t.endTime(), "GPS_TRIP_END", "GPS trip ended",
                        "Trip #" + t.tripId() + (t.distanceKm() == null ? "" : ", " + t.distanceKm() + " km"), null,
                        null, null, t.tripId()));
            }
        }
        gaps.forEach(g -> out.add(new TimelineEvent(g.from(), "GAP", "Stopped between GPS trips",
                duration(g.seconds()), null, g.lat(), g.lon(), null)));
        out.removeIf(e -> e.time() == null);
        out.sort(Comparator.comparing(TimelineEvent::time));
        return out;
    }

    private static void add(List<TimelineEvent> out, Instant time, String type, String title, String detail, Row d) {
        if (time != null) {
            out.add(new TimelineEvent(time, type, title, detail, null, null, null, d.id()));
        }
    }

    private static String duration(long s) {
        return s >= 3600 ? "%dh %dm".formatted(s / 3600, (s % 3600) / 60)
                : s >= 60 ? "%dm %ds".formatted(s / 60, s % 60) : s + "s";
    }

    private Integer radius(Double lat, Integer radiusM) {
        return lat == null ? null : radiusM != null ? radiusM : gps.defaultRadiusM();
    }

    // ---- list ---------------------------------------------------------------------------------------

    private static final Set<String> STATUSES = Set.of("ASSIGNED", "ACCEPTED", "DECLINED", "IN_PROGRESS", "COMPLETED",
            "CANCELLED");
    private static final Set<String> METHODS = Set.of("MANUAL", "GPS_AUTO");

    /** Master trips (dispatches) scheduled to start in [from, to) (default last 7 days, at most 92), newest first. */
    @Transactional(readOnly = true)
    public Page<MasterTripRow> list(long tenantId, ListFilter f) {
        TimeRanges.Range range = TimeRanges.of(f.from(), f.to(), LIST_DEFAULT_RANGE, LIST_MAX_RANGE);
        String status = upper(f.status(), STATUSES, "status");
        String startMethod = upper(f.startMethod(), METHODS, "startMethod");
        String completionMethod = upper(f.completionMethod(), METHODS, "completionMethod");
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(range.from()), Types.TIMESTAMP)
                .addValue("to", Times.utc(range.to()), Types.TIMESTAMP)
                .addValue("driverId", f.driverId(), Types.BIGINT).addValue("deviceId", f.deviceId(), Types.BIGINT)
                .addValue("status", status, Types.VARCHAR).addValue("startMethod", startMethod, Types.VARCHAR)
                .addValue("completionMethod", completionMethod, Types.VARCHAR)
                .addValue("offset", PageRequests.offset(f.pageNumber(), f.pageSize())).addValue("size", f.pageSize());
        String where = """
                 FROM dbo.dispatches s
                 JOIN dbo.devices d ON d.id = s.device_id
                 JOIN dbo.drivers r ON r.id = s.driver_id
                 WHERE (:tenantId = 0 OR s.tenant_id = :tenantId) AND s.scheduled_start >= :from AND s.scheduled_start < :to
                   AND (:driverId IS NULL OR s.driver_id = :driverId) AND (:deviceId IS NULL OR s.device_id = :deviceId)
                   AND (:status IS NULL OR s.status = :status)
                   AND (:startMethod IS NULL OR s.start_method = :startMethod)
                   AND (:completionMethod IS NULL OR s.completion_method = :completionMethod)
                """;
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + where, p, Long.class);
        List<MasterTripRow> rows = jdbc.queryForList("""
                SELECT s.id, s.title, s.status, s.gps_status, s.device_id, d.name AS device_name, s.driver_id,
                       r.name AS driver_name, s.origin, s.destination, s.scheduled_start, s.scheduled_end,
                       s.driver_started_at, s.system_started_at, s.start_method, s.started_at, s.driver_completed_at,
                       s.system_completed_at, s.completion_method, s.completed_at,
                       (SELECT COUNT(*) FROM dbo.trips tr WHERE tr.dispatch_id = s.id) AS gps_trip_count
                """ + where + " ORDER BY s.scheduled_start DESC, s.id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(r -> new MasterTripRow(Rows.id(r, "id"), Rows.str(r, "title"), Rows.str(r, "status"),
                        Rows.str(r, "gps_status"), Rows.id(r, "device_id"), Rows.str(r, "device_name"),
                        Rows.id(r, "driver_id"), Rows.str(r, "driver_name"), Rows.str(r, "origin"),
                        Rows.str(r, "destination"), Rows.instant(r, "scheduled_start"), Rows.instant(r, "scheduled_end"),
                        Rows.instant(r, "driver_started_at"), Rows.instant(r, "system_started_at"),
                        Rows.str(r, "start_method"), Rows.instant(r, "started_at"),
                        Rows.instant(r, "driver_completed_at"), Rows.instant(r, "system_completed_at"),
                        Rows.str(r, "completion_method"), Rows.instant(r, "completed_at"),
                        Rows.count(r, "gps_trip_count"))).toList();
        return PageRequests.page(rows, f.pageNumber(), f.pageSize(), total == null ? 0 : total);
    }

    private static String upper(String value, Set<String> allowed, String name) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(v)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, name + " must be one of " + allowed.stream().sorted().toList());
        }
        return v;
    }
}
