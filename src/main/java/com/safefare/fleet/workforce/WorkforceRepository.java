package com.safefare.fleet.workforce;

import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** dbo.driver_leave_requests, dbo.driver_shifts and dbo.driver_checklists. */
@Repository
public class WorkforceRepository {

    public record LeaveRow(long id, long driverId, String driverName, Long driverUserId, String leaveType,
                           LocalDate startDate, LocalDate endDate, String reason, String status, Long requestedBy,
                           Long decidedBy, String decidedByName, Instant decidedAt, String decisionNote, Instant createdAt) {
    }

    public record ShiftRow(long id, long driverId, String driverName, Long deviceId, String deviceName, Instant startedAt,
                           Instant endedAt, Double startLat, Double startLon, Double endLat, Double endLon,
                           BigDecimal startOdometerKm, BigDecimal endOdometerKm, String note) {
    }

    public record ChecklistRow(long id, long driverId, String driverName, Long deviceId, String deviceName, Long dispatchId,
                               Long shiftId, String items, boolean allPassed, int failedCount, String note,
                               Instant submittedAt) {
    }

    private static final String LEAVE_SELECT = """
            SELECT l.id, l.driver_id, r.name AS driver_name, r.user_id AS driver_user_id, l.leave_type, l.start_date,
                   l.end_date, l.reason, l.status, l.requested_by, l.decided_by, u.display_name AS decided_by_name,
                   l.decided_at, l.decision_note, l.created_at
            FROM dbo.driver_leave_requests l
            JOIN dbo.drivers r ON r.id = l.driver_id
            LEFT JOIN dbo.users u ON u.id = l.decided_by
            """;

    private static final String SHIFT_SELECT = """
            SELECT s.id, s.driver_id, r.name AS driver_name, s.device_id, d.name AS device_name, s.started_at, s.ended_at,
                   s.start_lat, s.start_lon, s.end_lat, s.end_lon, s.start_odometer_km, s.end_odometer_km, s.note
            FROM dbo.driver_shifts s
            JOIN dbo.drivers r ON r.id = s.driver_id
            LEFT JOIN dbo.devices d ON d.id = s.device_id
            """;

    private static final String CHECKLIST_SELECT = """
            SELECT c.id, c.driver_id, r.name AS driver_name, c.device_id, d.name AS device_name, c.dispatch_id, c.shift_id,
                   c.items, c.all_passed, c.failed_count, c.note, c.submitted_at
            FROM dbo.driver_checklists c
            JOIN dbo.drivers r ON r.id = c.driver_id
            LEFT JOIN dbo.devices d ON d.id = c.device_id
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public WorkforceRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---- leave --------------------------------------------------------------------------------------

    /** Leave requests overlapping the inclusive day range [from, to]. */
    public Page<LeaveRow> searchLeave(long tenantId, String status, Long driverId, LocalDate from, LocalDate to,
                                      int pageNumber, int pageSize) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId).addValue("status", status, Types.VARCHAR)
                .addValue("driverId", driverId, Types.BIGINT)
                .addValue("from", Rows.sqlDate(from), Types.DATE).addValue("to", Rows.sqlDate(to), Types.DATE)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        String where = """
                 WHERE (:tenantId = 0 OR l.tenant_id = :tenantId) AND (:status IS NULL OR l.status = :status)
                   AND (:driverId IS NULL OR l.driver_id = :driverId)
                   AND (:from IS NULL OR l.end_date >= :from) AND (:to IS NULL OR l.start_date <= :to)
                """;
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.driver_leave_requests l" + where, p, Long.class);
        List<LeaveRow> rows = jdbc.queryForList(LEAVE_SELECT + where
                + " ORDER BY l.start_date DESC, l.id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(WorkforceRepository::leave).toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    public Optional<LeaveRow> findLeave(long tenantId, long id) {
        return jdbc.queryForList(LEAVE_SELECT + " WHERE (:tenantId = 0 OR l.tenant_id = :tenantId) AND l.id = :id", Map.of("tenantId", tenantId, "id", id))
                .stream().map(WorkforceRepository::leave).findFirst();
    }

    public boolean leaveOverlaps(long tenantId, long driverId, LocalDate from, LocalDate to) {
        Long n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM dbo.driver_leave_requests WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND driver_id = :driverId
                  AND status IN ('PENDING','APPROVED') AND start_date <= :to AND end_date >= :from
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("driverId", driverId)
                .addValue("from", Rows.sqlDate(from), Types.DATE).addValue("to", Rows.sqlDate(to), Types.DATE), Long.class);
        return n != null && n > 0;
    }

    public long insertLeave(long tenantId, long driverId, String type, LocalDate from, LocalDate to, String reason,
                            Long requestedBy) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.driver_leave_requests (tenant_id, driver_id, leave_type, start_date, end_date, reason, requested_by)
                OUTPUT inserted.id VALUES (:tenantId, :driverId, :type, :from, :to, :reason, :requestedBy)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("driverId", driverId)
                .addValue("type", type, Types.VARCHAR).addValue("from", Rows.sqlDate(from), Types.DATE)
                .addValue("to", Rows.sqlDate(to), Types.DATE).addValue("reason", reason, Types.NVARCHAR)
                .addValue("requestedBy", requestedBy, Types.BIGINT), Long.class);
    }

    public boolean decideLeave(long tenantId, long id, List<String> from, String to, Long decidedBy, String note) {
        return jdbc.update("""
                UPDATE dbo.driver_leave_requests SET status = :to, decided_by = COALESCE(:decidedBy, decided_by),
                       decided_at = :now, decision_note = COALESCE(:note, decision_note), updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND status IN (:from)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("id", id).addValue("from", from)
                .addValue("to", to, Types.VARCHAR).addValue("decidedBy", decidedBy, Types.BIGINT)
                .addValue("note", Rows.truncate(note, 500), Types.NVARCHAR)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP)) > 0;
    }

    /** Open dispatches of the driver scheduled within the inclusive day range (affected by a leave). */
    public List<Long> dispatchesOnDays(long tenantId, long driverId, LocalDate from, LocalDate to) {
        return jdbc.queryForList("""
                SELECT id FROM dbo.dispatches WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND driver_id = :driverId
                  AND status IN ('ASSIGNED','ACCEPTED','IN_PROGRESS')
                  AND scheduled_start < :end AND scheduled_end > :start ORDER BY scheduled_start
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("driverId", driverId)
                .addValue("start", Times.utc(TimeRanges.startOf(from)), Types.TIMESTAMP)
                .addValue("end", Times.utc(TimeRanges.startOf(to.plusDays(1))), Types.TIMESTAMP),
                Long.class);
    }

    // ---- shifts -------------------------------------------------------------------------------------

    public Optional<ShiftRow> openShift(long tenantId, long driverId) {
        return jdbc.queryForList(SHIFT_SELECT + " WHERE (:tenantId = 0 OR s.tenant_id = :tenantId) AND s.driver_id = :driverId AND s.ended_at IS NULL",
                Map.of("tenantId", tenantId, "driverId", driverId)).stream().map(WorkforceRepository::shift).findFirst();
    }

    public Optional<ShiftRow> findShift(long tenantId, long id) {
        return jdbc.queryForList(SHIFT_SELECT + " WHERE (:tenantId = 0 OR s.tenant_id = :tenantId) AND s.id = :id", Map.of("tenantId", tenantId, "id", id))
                .stream().map(WorkforceRepository::shift).findFirst();
    }

    /** Shifts that started in [from, to). */
    public Page<ShiftRow> searchShifts(long tenantId, Long driverId, Instant from, Instant to, int pageNumber, int pageSize) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId).addValue("driverId", driverId, Types.BIGINT)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        String where = """
                 WHERE (:tenantId = 0 OR s.tenant_id = :tenantId) AND (:driverId IS NULL OR s.driver_id = :driverId)
                   AND s.started_at >= :from AND s.started_at < :to
                """;
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.driver_shifts s" + where, p, Long.class);
        List<ShiftRow> rows = jdbc.queryForList(SHIFT_SELECT + where
                + " ORDER BY s.started_at DESC, s.id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(WorkforceRepository::shift).toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    public long startShift(long tenantId, long driverId, Long deviceId, Instant at, Double lat, Double lon,
                           BigDecimal odometer, String note) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.driver_shifts (tenant_id, driver_id, device_id, started_at, start_lat, start_lon,
                                               start_odometer_km, note)
                OUTPUT inserted.id VALUES (:tenantId, :driverId, :deviceId, :at, :lat, :lon, :odometer, :note)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("driverId", driverId)
                .addValue("deviceId", deviceId, Types.BIGINT).addValue("at", Times.utc(at), Types.TIMESTAMP)
                .addValue("lat", lat, Types.DOUBLE).addValue("lon", lon, Types.DOUBLE)
                .addValue("odometer", odometer, Types.DECIMAL).addValue("note", note, Types.NVARCHAR), Long.class);
    }

    public boolean endShift(long tenantId, long id, Instant at, Double lat, Double lon, BigDecimal odometer, String note) {
        return jdbc.update("""
                UPDATE dbo.driver_shifts SET ended_at = :at, end_lat = :lat, end_lon = :lon, end_odometer_km = :odometer,
                       note = COALESCE(:note, note)
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND ended_at IS NULL
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("id", id)
                .addValue("at", Times.utc(at), Types.TIMESTAMP).addValue("lat", lat, Types.DOUBLE)
                .addValue("lon", lon, Types.DOUBLE).addValue("odometer", odometer, Types.DECIMAL)
                .addValue("note", note, Types.NVARCHAR)) > 0;
    }

    // ---- checklists ---------------------------------------------------------------------------------

    public long insertChecklist(long tenantId, long driverId, Long deviceId, Long dispatchId, Long shiftId, String items,
                                boolean allPassed, int failedCount, String note) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.driver_checklists (tenant_id, driver_id, device_id, dispatch_id, shift_id, items, all_passed,
                                                   failed_count, note, submitted_at)
                OUTPUT inserted.id VALUES (:tenantId, :driverId, :deviceId, :dispatchId, :shiftId, :items, :allPassed,
                                           :failed, :note, :now)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("driverId", driverId)
                .addValue("deviceId", deviceId, Types.BIGINT).addValue("dispatchId", dispatchId, Types.BIGINT)
                .addValue("shiftId", shiftId, Types.BIGINT).addValue("items", items, Types.NVARCHAR)
                .addValue("allPassed", allPassed, Types.BIT).addValue("failed", (short) failedCount, Types.SMALLINT)
                .addValue("note", note, Types.NVARCHAR).addValue("now", Times.utc(Times.now()), Types.TIMESTAMP), Long.class);
    }

    public Optional<ChecklistRow> findChecklist(long tenantId, long id) {
        return jdbc.queryForList(CHECKLIST_SELECT + " WHERE (:tenantId = 0 OR c.tenant_id = :tenantId) AND c.id = :id",
                Map.of("tenantId", tenantId, "id", id)).stream().map(WorkforceRepository::checklist).findFirst();
    }

    public Page<ChecklistRow> searchChecklists(long tenantId, Long driverId, Instant from, Instant to, int pageNumber,
                                               int pageSize) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId).addValue("driverId", driverId, Types.BIGINT)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        String where = """
                 WHERE (:tenantId = 0 OR c.tenant_id = :tenantId) AND (:driverId IS NULL OR c.driver_id = :driverId)
                   AND c.submitted_at >= :from AND c.submitted_at < :to
                """;
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.driver_checklists c" + where, p, Long.class);
        List<ChecklistRow> rows = jdbc.queryForList(CHECKLIST_SELECT + where
                + " ORDER BY c.submitted_at DESC, c.id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(WorkforceRepository::checklist).toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    // ---- availability -------------------------------------------------------------------------------

    /** Per active driver: approved / pending leave on the day, open shift, dispatches on the day and next 7 days. */
    public List<Map<String, Object>> availability(long tenantId, LocalDate day, Instant now) {
        Instant dayStart = TimeRanges.startOf(day);
        return jdbc.queryForList("""
                SELECT r.id, r.name, r.phone,
                       (SELECT TOP 1 l.id FROM dbo.driver_leave_requests l WHERE l.driver_id = r.id AND l.status = 'APPROVED'
                          AND l.start_date <= :day AND l.end_date >= :day) AS leave_id,
                       (SELECT TOP 1 l.leave_type FROM dbo.driver_leave_requests l WHERE l.driver_id = r.id AND l.status = 'APPROVED'
                          AND l.start_date <= :day AND l.end_date >= :day) AS leave_type,
                       (SELECT COUNT(*) FROM dbo.driver_leave_requests l WHERE l.driver_id = r.id AND l.status = 'PENDING'
                          AND l.start_date <= :day AND l.end_date >= :day) AS pending_leave,
                       (SELECT TOP 1 s.id FROM dbo.driver_shifts s WHERE s.driver_id = r.id AND s.ended_at IS NULL) AS open_shift_id,
                       (SELECT COUNT(*) FROM dbo.dispatches x WHERE x.driver_id = r.id AND x.status IN ('ASSIGNED','ACCEPTED','IN_PROGRESS')
                          AND x.scheduled_start < :dayEnd AND x.scheduled_end > :dayStart) AS dispatches_today,
                       (SELECT COALESCE(SUM(CAST(DATEDIFF(SECOND, x.scheduled_start, x.scheduled_end) AS bigint)), 0)
                          FROM dbo.dispatches x WHERE x.driver_id = r.id AND x.status IN ('ASSIGNED','ACCEPTED','IN_PROGRESS')
                          AND x.scheduled_start < :dayEnd AND x.scheduled_end > :dayStart) AS scheduled_seconds,
                       (SELECT COUNT(*) FROM dbo.dispatches x WHERE x.driver_id = r.id AND x.status = 'IN_PROGRESS') AS on_trip,
                       (SELECT COUNT(*) FROM dbo.dispatches x WHERE x.driver_id = r.id AND x.status IN ('ASSIGNED','ACCEPTED')
                          AND x.scheduled_start >= :now AND x.scheduled_start < :weekEnd) AS upcoming
                FROM dbo.drivers r
                WHERE (:tenantId = 0 OR r.tenant_id = :tenantId) AND r.deleted_at IS NULL AND r.status = 'ACTIVE'
                ORDER BY r.name, r.id
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("day", Rows.sqlDate(day), Types.DATE)
                .addValue("dayStart", Times.utc(dayStart), Types.TIMESTAMP)
                .addValue("dayEnd", Times.utc(dayStart.plus(Duration.ofDays(1))), Types.TIMESTAMP)
                .addValue("now", Times.utc(now), Types.TIMESTAMP)
                .addValue("weekEnd", Times.utc(now.plus(Duration.ofDays(7))), Types.TIMESTAMP));
    }

    private static LeaveRow leave(Map<String, Object> r) {
        return new LeaveRow(Rows.id(r, "id"), Rows.id(r, "driver_id"), Rows.str(r, "driver_name"),
                Rows.lng(r, "driver_user_id"), Rows.str(r, "leave_type"), Rows.date(r, "start_date"),
                Rows.date(r, "end_date"), Rows.str(r, "reason"), Rows.str(r, "status"), Rows.lng(r, "requested_by"),
                Rows.lng(r, "decided_by"), Rows.str(r, "decided_by_name"), Rows.instant(r, "decided_at"),
                Rows.str(r, "decision_note"), Rows.instant(r, "created_at"));
    }

    private static ShiftRow shift(Map<String, Object> r) {
        return new ShiftRow(Rows.id(r, "id"), Rows.id(r, "driver_id"), Rows.str(r, "driver_name"), Rows.lng(r, "device_id"),
                Rows.str(r, "device_name"), Rows.instant(r, "started_at"), Rows.instant(r, "ended_at"),
                Rows.dbl(r, "start_lat"), Rows.dbl(r, "start_lon"), Rows.dbl(r, "end_lat"), Rows.dbl(r, "end_lon"),
                Rows.decimal(r, "start_odometer_km"), Rows.decimal(r, "end_odometer_km"), Rows.str(r, "note"));
    }

    private static ChecklistRow checklist(Map<String, Object> r) {
        return new ChecklistRow(Rows.id(r, "id"), Rows.id(r, "driver_id"), Rows.str(r, "driver_name"),
                Rows.lng(r, "device_id"), Rows.str(r, "device_name"), Rows.lng(r, "dispatch_id"), Rows.lng(r, "shift_id"),
                Rows.str(r, "items"), Boolean.TRUE.equals(Rows.bool(r, "all_passed")), Rows.count(r, "failed_count"),
                Rows.str(r, "note"), Rows.instant(r, "submitted_at"));
    }
}
