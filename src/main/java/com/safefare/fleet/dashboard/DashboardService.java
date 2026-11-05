package com.safefare.fleet.dashboard;

import com.safefare.fleet.alert.AlertRepository;
import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.alert.AlertSql;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.dispatch.DispatchRepository;
import com.safefare.fleet.driver.DriverRepository;
import com.safefare.fleet.driver.DriverService.AssignmentDto;
import com.safefare.fleet.notification.NotificationService;
import com.safefare.fleet.security.AuthPrincipal;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Fleet Overview Dashboard (web and owner mobile) and Vehicle Detail Panel, computed from local data: device status
 * comes from dbo.device_latest_state (refreshed by GET /monitor/realtime), safety events from dbo.alarms, trips from
 * dbo.trips and dispatches. "Today" is the current UTC day.
 */
@Service
public class DashboardService {

    /** Status of a device: its latest state, with an expired service taking precedence. */
    static final String STATUS = """
            CASE WHEN ls.status_code = 4 OR (d.expires_at IS NOT NULL AND d.expires_at < :now) THEN 'EXPIRED'
                 WHEN ls.status_code IS NULL OR ls.status_code = 3 THEN 'NEVER_ONLINE'
                 WHEN ls.status_code = 0 THEN 'OFFLINE'
                 WHEN ls.status_code = 1 THEN 'DRIVING'
                 WHEN ls.status_code = 2 THEN 'PARKED'
                 ELSE 'IDLING' END
            """;

    private static final List<String> STATUSES = List.of("DRIVING", "IDLING", "PARKED", "OFFLINE", "NEVER_ONLINE", "EXPIRED");
    private static final Map<String, String> LABELS = Map.of("DRIVING", "Driving", "IDLING", "Idling", "PARKED", "Parked",
            "OFFLINE", "Offline", "NEVER_ONLINE", "Never online", "EXPIRED", "Service expired");

    public record VehicleCounts(int total, int online, int offline, int neverOnline, int expired, int driving, int idling,
                                int parked) {
    }

    public record StatusSlice(String status, String label, int count, double percent) {
    }

    public record ActiveTrips(int tripsInProgress, int dispatchesInProgress, int dispatchesToday,
                              Map<String, Integer> dispatchesTodayByStatus, int tripsToday, BigDecimal distanceTodayKm) {
    }

    public record SafetySummary(Instant from, Instant to, int total, int open, int severe, int ai, int routine,
                                Map<String, Integer> bySeverity, List<AlertRow> latestOpen) {
    }

    public record DeviceHealth(int online, int offline, int neverOnline, int expired, int staleOver24h, int lowBattery,
                               int videoCapable, int serviceExpiring30Days, int insuranceDue30Days, int maintenanceDue30Days) {
    }

    public record TrendDay(LocalDate day, int alarms, int severeAlarms, int trips, BigDecimal distanceKm) {
    }

    public record Operations(int pendingLeaveRequests, int pendingSwapRequests, int driversOnLeaveToday, int activeDrivers,
                             int licencesExpiring30Days, long unreadNotifications) {
    }

    public record OverviewDto(Instant generatedAt, VehicleCounts vehicles, ActiveTrips trips, SafetySummary safety,
                              DeviceHealth health, Operations operations) {
    }

    public record VehicleSummaryDto(Map<String, Object> vehicle, String status, String statusLabel, Map<String, Object> state,
                                    AssignmentDto currentDriver, String vendorDriverName, Map<String, Object> today,
                                    int openAlerts, List<AlertRow> recentAlerts, DispatchRepository.Row currentDispatch) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final AlertRepository alerts;
    private final DriverRepository drivers;
    private final DispatchRepository dispatches;
    private final NotificationService notifications;

    public DashboardService(NamedParameterJdbcTemplate jdbc, AlertRepository alerts, DriverRepository drivers,
                            DispatchRepository dispatches, NotificationService notifications) {
        this.jdbc = jdbc;
        this.alerts = alerts;
        this.drivers = drivers;
        this.dispatches = dispatches;
        this.notifications = notifications;
    }

    @Transactional(readOnly = true)
    public OverviewDto overview(AuthPrincipal me) {
        long tenantId = me.tenantId();
        return new OverviewDto(Times.now(), vehicles(tenantId), activeTrips(tenantId), safety(tenantId, null, null),
                health(tenantId), operations(me));
    }

    @Transactional(readOnly = true)
    public VehicleCounts vehicles(long tenantId) {
        Map<String, Integer> c = statusCounts(tenantId);
        int driving = c.getOrDefault("DRIVING", 0);
        int idling = c.getOrDefault("IDLING", 0);
        int parked = c.getOrDefault("PARKED", 0);
        return new VehicleCounts(c.values().stream().mapToInt(Integer::intValue).sum(), driving + idling + parked,
                c.getOrDefault("OFFLINE", 0), c.getOrDefault("NEVER_ONLINE", 0), c.getOrDefault("EXPIRED", 0),
                driving, idling, parked);
    }

    /** Fleet Status Distribution: every status with count and share of the fleet. */
    @Transactional(readOnly = true)
    public List<StatusSlice> statusDistribution(long tenantId) {
        Map<String, Integer> c = statusCounts(tenantId);
        int total = c.values().stream().mapToInt(Integer::intValue).sum();
        return STATUSES.stream().map(s -> {
            int n = c.getOrDefault(s, 0);
            return new StatusSlice(s, LABELS.get(s), n, total == 0 ? 0 : Math.round(n * 1000.0 / total) / 10.0);
        }).toList();
    }

    @Transactional(readOnly = true)
    public ActiveTrips activeTrips(long tenantId) {
        TimeRanges.Range today = TimeRanges.today();
        MapSqlParameterSource p = today(tenantId, today);
        Map<String, Object> trips = jdbc.queryForMap("""
                SELECT (SELECT COUNT(*) FROM dbo.trips WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND end_time IS NULL) AS open_trips,
                       (SELECT COUNT(*) FROM dbo.trips WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND start_time >= :from) AS trips_today,
                       (SELECT COALESCE(SUM(distance_km), 0) FROM dbo.trips WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND start_time >= :from)
                           AS distance_today,
                       (SELECT COUNT(*) FROM dbo.dispatches WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND status = 'IN_PROGRESS') AS in_progress
                """, p);
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        for (String s : List.of("ASSIGNED", "ACCEPTED", "DECLINED", "IN_PROGRESS", "COMPLETED", "CANCELLED")) {
            byStatus.put(s, 0);
        }
        jdbc.queryForList("""
                SELECT status, COUNT(*) AS n FROM dbo.dispatches
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND scheduled_start < :dayEnd AND scheduled_end > :from GROUP BY status
                """, p).forEach(r -> byStatus.put(Rows.str(r, "status"), Rows.count(r, "n")));
        int todayCount = byStatus.values().stream().mapToInt(Integer::intValue).sum();
        return new ActiveTrips(Rows.count(trips, "open_trips"), Rows.count(trips, "in_progress"), todayCount, byStatus,
                Rows.count(trips, "trips_today"), Rows.decimal(trips, "distance_today"));
    }

    /** Safety Events Summary for [from, to) (default today). */
    @Transactional(readOnly = true)
    public SafetySummary safety(long tenantId, Instant from, Instant to) {
        TimeRanges.Range range = from == null && to == null ? TimeRanges.today()
                : TimeRanges.of(from, to, Duration.ofDays(1), Duration.ofDays(92));
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(range.from()), Types.TIMESTAMP).addValue("to", Times.utc(range.to()), Types.TIMESTAMP);
        String where = AlertSql.FROM + " WHERE (:tenantId = 0 OR a.tenant_id = :tenantId) AND a.alarm_time >= :from AND a.alarm_time < :to"
                + AlertSql.SAFETY_ONLY;
        Map<String, Object> t = jdbc.queryForMap("""
                SELECT COUNT(*) AS total,
                       SUM(CASE WHEN a.handling_status IN""" + AlertSql.OPEN_STATUSES + """
                 THEN 1 ELSE 0 END) AS open_count,
                       SUM(CASE WHEN a.severity = 1 THEN 1 ELSE 0 END) AS severe,
                       SUM(CASE WHEN t.category = 3 THEN 0 ELSE 1 END) AS ai,
                       SUM(CASE WHEN t.category = 3 THEN 1 ELSE 0 END) AS routine
                """ + where, p);
        Map<String, Integer> bySeverity = new LinkedHashMap<>(Map.of("1", 0, "2", 0, "3", 0, "4", 0));
        jdbc.queryForList("SELECT a.severity, COUNT(*) AS n" + where + " GROUP BY a.severity", p)
                .forEach(r -> bySeverity.put(String.valueOf(Rows.small(r, "severity")), Rows.count(r, "n")));
        List<AlertRow> latest = alerts.searchSafety(tenantId, new AlertRepository.Query(range.from(), range.to(),
                List.of("NEW", "ACKNOWLEDGED", "IN_PROGRESS"), null, null, null, null, null, null, null, 1, 5)).getContent();
        return new SafetySummary(range.from(), range.to(), Rows.count(t, "total"), Rows.count(t, "open_count"),
                Rows.count(t, "severe"), Rows.count(t, "ai"), Rows.count(t, "routine"), new TreeMap<>(bySeverity), latest);
    }

    /** Device Health Summary: connectivity, stale data, low battery and upcoming service / insurance / maintenance dates. */
    @Transactional(readOnly = true)
    public DeviceHealth health(long tenantId) {
        Instant now = Times.now();
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("now", Times.utc(now), Types.TIMESTAMP)
                .addValue("stale", Times.utc(now.minus(Duration.ofHours(24))), Types.TIMESTAMP)
                .addValue("soon", Times.utc(now.plus(Duration.ofDays(30))), Types.TIMESTAMP);
        Map<String, Object> h = jdbc.queryForMap("""
                SELECT SUM(CASE WHEN ls.received_at IS NOT NULL AND ls.received_at < :stale THEN 1 ELSE 0 END) AS stale,
                       SUM(CASE WHEN ls.battery_pct IS NOT NULL AND ls.battery_pct < 20 THEN 1 ELSE 0 END) AS low_battery,
                       SUM(CASE WHEN ls.video_capable = 1 OR d.camera_count > 0 THEN 1 ELSE 0 END) AS video,
                       SUM(CASE WHEN d.expires_at >= :now AND d.expires_at < :soon THEN 1 ELSE 0 END) AS service_soon,
                       SUM(CASE WHEN d.insurance_due_at < :soon THEN 1 ELSE 0 END) AS insurance_soon,
                       SUM(CASE WHEN d.maintenance_due_at < :soon THEN 1 ELSE 0 END) AS maintenance_soon
                FROM dbo.devices d LEFT JOIN dbo.device_latest_state ls ON ls.device_id = d.id
                WHERE (:tenantId = 0 OR d.tenant_id = :tenantId) AND d.deleted_at IS NULL
                """, p);
        VehicleCounts v = vehicles(tenantId);
        return new DeviceHealth(v.online(), v.offline(), v.neverOnline(), v.expired(), Rows.count(h, "stale"),
                Rows.count(h, "low_battery"), Rows.count(h, "video"), Rows.count(h, "service_soon"),
                Rows.count(h, "insurance_soon"), Rows.count(h, "maintenance_soon"));
    }

    /** Fleet Activity and Alarm Trend: one row per UTC day in [from, to) (default last 14 days, at most 92). */
    @Transactional(readOnly = true)
    public List<TrendDay> trends(long tenantId, Instant from, Instant to) {
        TimeRanges.Range range = TimeRanges.of(from, to, Duration.ofDays(14), Duration.ofDays(92));
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(range.from()), Types.TIMESTAMP).addValue("to", Times.utc(range.to()), Types.TIMESTAMP);
        Map<LocalDate, Map<String, Object>> alarmDays = jdbc.queryForList("""
                SELECT CAST(alarm_time AS date) AS day, COUNT(*) AS n, SUM(CASE WHEN severity = 1 THEN 1 ELSE 0 END) AS severe
                FROM dbo.alarms WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND alarm_time >= :from AND alarm_time < :to
                GROUP BY CAST(alarm_time AS date)
                """, p).stream().collect(Collectors.toMap(r -> Rows.date(r, "day"), Function.identity()));
        Map<LocalDate, Map<String, Object>> tripDays = jdbc.queryForList("""
                SELECT CAST(start_time AS date) AS day, COUNT(*) AS n, COALESCE(SUM(distance_km), 0) AS km
                FROM dbo.trips WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND start_time >= :from AND start_time < :to
                GROUP BY CAST(start_time AS date)
                """, p).stream().collect(Collectors.toMap(r -> Rows.date(r, "day"), Function.identity()));
        List<TrendDay> days = new ArrayList<>();
        LocalDate last = LocalDate.ofInstant(range.to().minusMillis(1), ZoneOffset.UTC);
        for (LocalDate day = LocalDate.ofInstant(range.from(), ZoneOffset.UTC); !day.isAfter(last); day = day.plusDays(1)) {
            Map<String, Object> a = alarmDays.getOrDefault(day, Map.of());
            Map<String, Object> t = tripDays.getOrDefault(day, Map.of());
            BigDecimal km = Rows.decimal(t, "km");
            days.add(new TrendDay(day, Rows.count(a, "n"), Rows.count(a, "severe"), Rows.count(t, "n"),
                    km == null ? BigDecimal.ZERO : km));
        }
        return days;
    }

    /** Vehicle Detail Panel: identity, latest state, current driver, today's activity, alerts and current dispatch. */
    @Transactional(readOnly = true)
    public VehicleSummaryDto vehicle(long tenantId, long deviceId) {
        Instant now = Times.now();
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId).addValue("id", deviceId)
                .addValue("now", Times.utc(now), Types.TIMESTAMP);
        Map<String, Object> row = jdbc.queryForList("""
                SELECT d.id, d.name, d.terminal_no, d.vendor_vehicle_id, d.group_id, g.name AS group_name, d.sim_number,
                       d.plate_color, d.camera_count, d.frame_no, d.remark, d.activated_at, d.expires_at, d.insurance_due_at,
                       d.maintenance_due_at, d.driver_name, d.driver_phone, d.terminal_model, d.firmware_version,
                       ls.device_time, ls.received_at, ls.lat, ls.lon, ls.speed_kmh, ls.direction_deg, ls.mileage_km,
                       ls.status_code, ls.acc_on, ls.battery_pct, ls.gsm_signal, ls.network_type, ls.active_alarm,
                       ls.video_capable,
                """ + STATUS + """
                       AS status
                FROM dbo.devices d
                LEFT JOIN dbo.device_groups g ON g.id = d.group_id
                LEFT JOIN dbo.device_latest_state ls ON ls.device_id = d.id
                WHERE (:tenantId = 0 OR d.tenant_id = :tenantId) AND d.id = :id AND d.deleted_at IS NULL
                """, p).stream().findFirst().orElseThrow(() -> ApiException.notFound("Device"));
        Map<String, Object> vehicle = pick(row, "id", "name", "terminal_no", "vendor_vehicle_id", "group_id", "group_name",
                "sim_number", "plate_color", "camera_count", "frame_no", "remark", "activated_at", "expires_at",
                "insurance_due_at", "maintenance_due_at", "terminal_model", "firmware_version");
        Map<String, Object> state = pick(row, "device_time", "received_at", "lat", "lon", "speed_kmh", "direction_deg",
                "mileage_km", "status_code", "acc_on", "battery_pct", "gsm_signal", "network_type", "active_alarm",
                "video_capable");
        TimeRanges.Range today = TimeRanges.today();
        Map<String, Object> t = jdbc.queryForMap("""
                SELECT (SELECT COUNT(*) FROM dbo.trips WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :id AND start_time >= :from)
                           AS trips,
                       (SELECT COALESCE(SUM(distance_km), 0) FROM dbo.trips WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :id
                           AND start_time >= :from) AS distance_km,
                       (SELECT COUNT(*) FROM dbo.alarms WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :id AND alarm_time >= :from)
                           AS alarms,
                       (SELECT COUNT(*) FROM dbo.alarms WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :id
                           AND handling_status IN""" + AlertSql.OPEN_STATUSES + ") AS open_alarms",
                today(tenantId, today).addValue("id", deviceId));
        Map<String, Object> todayStats = new LinkedHashMap<>();
        todayStats.put("trips", Rows.count(t, "trips"));
        todayStats.put("distanceKm", Rows.decimal(t, "distance_km"));
        todayStats.put("alarms", Rows.count(t, "alarms"));
        List<AlertRow> recent = alerts.search(tenantId, new AlertRepository.Query(now.minus(Duration.ofDays(30)), now.plusMillis(1),
                null, null, null, List.of(deviceId), null, null, null, null, 1, 5)).getContent();
        DispatchRepository.Row dispatch = dispatches.search(tenantId, now.minus(Duration.ofHours(12)), now.plus(Duration.ofHours(24)),
                List.of("IN_PROGRESS", "ACCEPTED", "ASSIGNED"), null, deviceId, 1, 1).stream().findFirst().orElse(null);
        AssignmentDto driver = drivers.currentOfDevice(tenantId, deviceId, now).map(a -> new AssignmentDto(a.id(), a.deviceId(),
                a.deviceName(), a.terminalNo(), a.driverId(), a.driverName(), a.assignedFrom(), a.assignedTo(), a.source(),
                true)).orElse(null);
        String status = Rows.str(row, "status");
        return new VehicleSummaryDto(vehicle, status, LABELS.get(status), state, driver, Rows.str(row, "driver_name"),
                todayStats, Rows.count(t, "open_alarms"), recent, dispatch);
    }

    Operations operations(AuthPrincipal me) {
        LocalDate today = TimeRanges.todayUtc();
        Map<String, Object> o = jdbc.queryForMap("""
                SELECT (SELECT COUNT(*) FROM dbo.driver_leave_requests WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND status = 'PENDING') AS leave,
                       (SELECT COUNT(*) FROM dbo.dispatch_swap_requests WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND status = 'PENDING') AS swaps,
                       (SELECT COUNT(DISTINCT driver_id) FROM dbo.driver_leave_requests WHERE (:tenantId = 0 OR tenant_id = :tenantId)
                           AND status = 'APPROVED' AND start_date <= :day AND end_date >= :day) AS on_leave,
                       (SELECT COUNT(*) FROM dbo.drivers WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL AND status = 'ACTIVE')
                           AS drivers,
                       (SELECT COUNT(*) FROM dbo.drivers WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL
                           AND licence_expires_on IS NOT NULL AND licence_expires_on <= :soon) AS licences
                """, new MapSqlParameterSource("tenantId", me.tenantId()).addValue("day", Rows.sqlDate(today), Types.DATE)
                .addValue("soon", Rows.sqlDate(today.plusDays(30)), Types.DATE));
        return new Operations(Rows.count(o, "leave"), Rows.count(o, "swaps"), Rows.count(o, "on_leave"),
                Rows.count(o, "drivers"), Rows.count(o, "licences"), notifications.unreadCount(me));
    }

    private Map<String, Integer> statusCounts(long tenantId) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        jdbc.queryForList("SELECT x.status, COUNT(*) AS n FROM (SELECT " + STATUS + """
                 AS status
                FROM dbo.devices d LEFT JOIN dbo.device_latest_state ls ON ls.device_id = d.id
                WHERE (:tenantId = 0 OR d.tenant_id = :tenantId) AND d.deleted_at IS NULL) x
                GROUP BY x.status
                """, new MapSqlParameterSource("tenantId", tenantId)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP))
                .forEach(r -> counts.put(Rows.str(r, "status"), Rows.count(r, "n")));
        return counts;
    }

    private static MapSqlParameterSource today(long tenantId, TimeRanges.Range today) {
        return new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(today.from()), Types.TIMESTAMP)
                .addValue("dayEnd", Times.utc(today.from().plus(Duration.ofDays(1))), Types.TIMESTAMP);
    }

    /** Selected columns with camelCase keys; datetime values become instants. */
    private static Map<String, Object> pick(Map<String, Object> row, String... columns) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String c : columns) {
            Object v = row.get(c);
            Instant instant = Times.fromJdbc(v);
            out.put(camel(c), instant != null ? instant : v);
        }
        return out;
    }

    private static String camel(String column) {
        StringBuilder sb = new StringBuilder();
        boolean upper = false;
        for (char ch : column.toCharArray()) {
            if (ch == '_') {
                upper = true;
            } else {
                sb.append(upper ? Character.toUpperCase(ch) : ch);
                upper = false;
            }
        }
        return sb.toString();
    }
}
