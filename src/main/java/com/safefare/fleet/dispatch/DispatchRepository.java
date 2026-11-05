package com.safefare.fleet.dispatch;

import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** dbo.dispatches and dbo.dispatch_swap_requests, plus the lookups used by conflict detection. */
@Repository
public class DispatchRepository {

    public static final List<String> OPEN = List.of("ASSIGNED", "ACCEPTED", "IN_PROGRESS");

    public record Values(long deviceId, long driverId, String title, String origin, String destination, String routeNotes,
                         String instructions, Instant reportingTime, Instant scheduledStart, Instant scheduledEnd) {
    }

    public record Row(long id, long tenantId, long deviceId, String deviceName, String terminalNo, long driverId, String driverName,
                      Long driverUserId, String title, String origin, String destination, String routeNotes,
                      String instructions, Instant reportingTime, Instant scheduledStart, Instant scheduledEnd,
                      @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"ASSIGNED", "ACCEPTED", "DECLINED", "IN_PROGRESS", "COMPLETED", "CANCELLED"})
                      String status, String declineReason, String cancelReason, Instant respondedAt, Instant startedAt,
                      Instant completedAt, Long createdBy, Instant createdAt, Instant updatedAt, Long pendingSwapRequestId) {
    }

    public record SwapRow(long id, long dispatchId, String dispatchTitle, Instant scheduledStart, Instant scheduledEnd,
                          long fromDriverId, String fromDriverName, Long toDriverId, String toDriverName, String reason,
                          @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"PENDING", "APPROVED", "REJECTED", "CANCELLED"})
                          String status, Long requestedBy, String requestedByName, Long decidedBy, Instant decidedAt,
                          String decisionNote, Instant createdAt) {
    }

    public record LeaveRef(long id, String status, LocalDate startDate, LocalDate endDate, String leaveType) {
    }

    public record VehicleRef(long id, String name, Instant expiresAt, Instant insuranceDueAt, Instant maintenanceDueAt,
                             Short statusCode, Instant lastReceivedAt) {
    }

    /** {@code items} is the stored JSON array of {key, critical, passed, ...}. */
    public record ChecklistRef(long id, boolean allPassed, int failedCount, Instant submittedAt, String items) {
    }

    private static final String SELECT = """
            SELECT s.id, s.tenant_id, s.device_id, d.name AS device_name, d.terminal_no, s.driver_id, r.name AS driver_name,
                   r.user_id AS driver_user_id, s.title, s.origin, s.destination, s.route_notes, s.instructions,
                   s.reporting_time, s.scheduled_start, s.scheduled_end, s.status, s.decline_reason, s.cancel_reason,
                   s.responded_at, s.started_at, s.completed_at, s.created_by, s.created_at, s.updated_at,
                   (SELECT TOP 1 q.id FROM dbo.dispatch_swap_requests q WHERE q.dispatch_id = s.id AND q.status = 'PENDING')
                       AS pending_swap_id
            FROM dbo.dispatches s
            JOIN dbo.devices d ON d.id = s.device_id
            JOIN dbo.drivers r ON r.id = s.driver_id
            """;

    private static final String SWAP_SELECT = """
            SELECT q.id, q.dispatch_id, s.title, s.scheduled_start, s.scheduled_end, q.from_driver_id, fr.name AS from_name,
                   q.to_driver_id, tr.name AS to_name, q.reason, q.status, q.requested_by, u.display_name AS requested_by_name,
                   q.decided_by, q.decided_at, q.decision_note, q.created_at
            FROM dbo.dispatch_swap_requests q
            JOIN dbo.dispatches s ON s.id = q.dispatch_id
            JOIN dbo.drivers fr ON fr.id = q.from_driver_id
            LEFT JOIN dbo.drivers tr ON tr.id = q.to_driver_id
            LEFT JOIN dbo.users u ON u.id = q.requested_by
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public DispatchRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Dispatches whose scheduled period overlaps [from, to). */
    public Page<Row> search(long tenantId, Instant from, Instant to, List<String> statuses, Long driverId, Long deviceId,
                            int pageNumber, int pageSize) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP)
                .addValue("statusAll", statuses == null || statuses.isEmpty(), Types.BIT)
                .addValue("statuses", statuses == null || statuses.isEmpty() ? List.of("") : statuses)
                .addValue("driverId", driverId, Types.BIGINT).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        String where = """
                 WHERE (:tenantId = 0 OR s.tenant_id = :tenantId) AND s.scheduled_start < :to AND s.scheduled_end > :from
                   AND (:statusAll = 1 OR s.status IN (:statuses))
                   AND (:driverId IS NULL OR s.driver_id = :driverId) AND (:deviceId IS NULL OR s.device_id = :deviceId)
                """;
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.dispatches s" + where, p, Long.class);
        List<Row> rows = jdbc.queryForList(SELECT + where
                + " ORDER BY s.scheduled_start, s.id OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(DispatchRepository::row).toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    public Optional<Row> find(long tenantId, long id) {
        return jdbc.queryForList(SELECT + " WHERE (:tenantId = 0 OR s.tenant_id = :tenantId) AND s.id = :id", Map.of("tenantId", tenantId, "id", id))
                .stream().map(DispatchRepository::row).findFirst();
    }

    public long insert(long tenantId, Long createdBy, Values v) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.dispatches (tenant_id, device_id, driver_id, title, origin, destination, route_notes,
                                            instructions, reporting_time, scheduled_start, scheduled_end, status, created_by)
                OUTPUT inserted.id
                VALUES (:tenantId, :deviceId, :driverId, :title, :origin, :destination, :routeNotes, :instructions,
                        :reporting, :start, :end, 'ASSIGNED', :createdBy)
                """, values(tenantId, v).addValue("createdBy", createdBy, Types.BIGINT), Long.class);
    }

    /** Replaces the plan and sends it back to the driver (status ASSIGNED). */
    public void update(long tenantId, long id, Values v) {
        jdbc.update("""
                UPDATE dbo.dispatches SET device_id = :deviceId, driver_id = :driverId, title = :title, origin = :origin,
                       destination = :destination, route_notes = :routeNotes, instructions = :instructions,
                       reporting_time = :reporting, scheduled_start = :start, scheduled_end = :end, status = 'ASSIGNED',
                       decline_reason = NULL, responded_at = NULL, updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id
                """, values(tenantId, v).addValue("id", id).addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    /**
     * Status change guarded by the current status. {@code column} (responded_at / started_at / completed_at) is set to
     * now when given; {@code reasonColumn} (decline_reason / cancel_reason) receives {@code reason}.
     */
    public boolean transition(long tenantId, long id, Collection<String> from, String to, String column,
                              String reasonColumn, String reason) {
        String set = "status = :to, updated_at = :now"
                + (column == null ? "" : ", " + column + " = :now")
                + (reasonColumn == null ? "" : ", " + reasonColumn + " = :reason");
        return jdbc.update("UPDATE dbo.dispatches SET " + set + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND status IN (:from)",
                new MapSqlParameterSource("tenantId", tenantId).addValue("id", id).addValue("from", from)
                        .addValue("to", to, Types.VARCHAR).addValue("reason", Rows.truncate(reason, 500), Types.NVARCHAR)
                        .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP)) > 0;
    }

    public void reassign(long tenantId, long id, long driverId) {
        jdbc.update("""
                UPDATE dbo.dispatches SET driver_id = :driverId, status = 'ASSIGNED', decline_reason = NULL,
                       responded_at = NULL, updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("id", id).addValue("driverId", driverId)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    // ---- conflict lookups ---------------------------------------------------------------------------

    /** Open dispatches of the driver or the vehicle overlapping [start, end), excluding one dispatch. */
    public List<Row> overlapping(long tenantId, Long driverId, Long deviceId, Instant start, Instant end, Long excludeId) {
        return jdbc.queryForList(SELECT + """
                 WHERE (:tenantId = 0 OR s.tenant_id = :tenantId) AND s.status IN ('ASSIGNED','ACCEPTED','IN_PROGRESS')
                   AND s.scheduled_start < :end AND s.scheduled_end > :start AND (:exclude IS NULL OR s.id <> :exclude)
                   AND ((:driverId IS NOT NULL AND s.driver_id = :driverId) OR (:deviceId IS NOT NULL AND s.device_id = :deviceId))
                 ORDER BY s.scheduled_start
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("driverId", driverId, Types.BIGINT)
                .addValue("deviceId", deviceId, Types.BIGINT).addValue("exclude", excludeId, Types.BIGINT)
                .addValue("start", Times.utc(start), Types.TIMESTAMP).addValue("end", Times.utc(end), Types.TIMESTAMP))
                .stream().map(DispatchRepository::row).toList();
    }

    /** Pending or approved leave of the driver overlapping the inclusive day range. */
    public List<LeaveRef> leaveOverlapping(long tenantId, long driverId, LocalDate from, LocalDate to) {
        return jdbc.queryForList("""
                SELECT id, status, start_date, end_date, leave_type FROM dbo.driver_leave_requests
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND driver_id = :driverId AND status IN ('PENDING','APPROVED')
                  AND start_date <= :to AND end_date >= :from ORDER BY start_date
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("driverId", driverId)
                .addValue("from", Rows.sqlDate(from), Types.DATE).addValue("to", Rows.sqlDate(to), Types.DATE))
                .stream().map(r -> new LeaveRef(Rows.id(r, "id"), Rows.str(r, "status"), Rows.date(r, "start_date"),
                        Rows.date(r, "end_date"), Rows.str(r, "leave_type"))).toList();
    }

    /** Scheduled seconds of open dispatches of the driver that start on the given UTC day, excluding one dispatch. */
    public long scheduledSecondsOnDay(long tenantId, long driverId, LocalDate day, Long excludeId) {
        Long n = jdbc.queryForObject("""
                SELECT COALESCE(SUM(CAST(DATEDIFF(SECOND, scheduled_start, scheduled_end) AS bigint)), 0) FROM dbo.dispatches
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND driver_id = :driverId AND status IN ('ASSIGNED','ACCEPTED','IN_PROGRESS')
                  AND CAST(scheduled_start AS date) = :day AND (:exclude IS NULL OR id <> :exclude)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("driverId", driverId)
                .addValue("day", Rows.sqlDate(day), Types.DATE).addValue("exclude", excludeId, Types.BIGINT), Long.class);
        return n == null ? 0 : n;
    }

    public Optional<VehicleRef> vehicle(long tenantId, long deviceId) {
        return jdbc.queryForList("""
                SELECT d.id, d.name, d.expires_at, d.insurance_due_at, d.maintenance_due_at, ls.status_code, ls.received_at
                FROM dbo.devices d LEFT JOIN dbo.device_latest_state ls ON ls.device_id = d.id
                WHERE (:tenantId = 0 OR d.tenant_id = :tenantId) AND d.id = :id AND d.deleted_at IS NULL
                """, Map.of("tenantId", tenantId, "id", deviceId)).stream().map(r -> new VehicleRef(Rows.id(r, "id"),
                Rows.str(r, "name"), Rows.instant(r, "expires_at"), Rows.instant(r, "insurance_due_at"),
                Rows.instant(r, "maintenance_due_at"), Rows.small(r, "status_code"), Rows.instant(r, "received_at"))).findFirst();
    }

    /** Driver the vehicle is assigned to at {@code at}, if any. */
    public Optional<Long> assignedDriver(long tenantId, long deviceId, Instant at) {
        return jdbc.queryForList("""
                SELECT TOP 1 driver_id FROM dbo.device_driver_assignments
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :deviceId AND assigned_from <= :at
                  AND (assigned_to IS NULL OR assigned_to > :at) ORDER BY assigned_from DESC
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", deviceId)
                .addValue("at", Times.utc(at), Types.TIMESTAMP), Long.class).stream().findFirst();
    }

    /** Latest readiness checklist for the dispatch, or by the driver for the vehicle since {@code since}. */
    public Optional<ChecklistRef> latestChecklist(long tenantId, long dispatchId, long driverId, long deviceId, Instant since) {
        return jdbc.queryForList("""
                SELECT TOP 1 id, all_passed, failed_count, submitted_at, items FROM dbo.driver_checklists
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND (dispatch_id = :dispatchId
                      OR (driver_id = :driverId AND device_id = :deviceId AND submitted_at >= :since))
                ORDER BY submitted_at DESC, id DESC
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("dispatchId", dispatchId)
                .addValue("driverId", driverId).addValue("deviceId", deviceId)
                .addValue("since", Times.utc(since), Types.TIMESTAMP)).stream()
                .map(r -> new ChecklistRef(Rows.id(r, "id"), Boolean.TRUE.equals(Rows.bool(r, "all_passed")),
                        Rows.count(r, "failed_count"), Rows.instant(r, "submitted_at"), Rows.str(r, "items"))).findFirst();
    }

    // ---- swap requests ------------------------------------------------------------------------------

    public long insertSwap(long tenantId, long dispatchId, long fromDriverId, Long toDriverId, String reason, Long requestedBy) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.dispatch_swap_requests (tenant_id, dispatch_id, from_driver_id, to_driver_id, reason, requested_by)
                OUTPUT inserted.id VALUES (:tenantId, :dispatchId, :fromDriver, :toDriver, :reason, :requestedBy)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("dispatchId", dispatchId)
                .addValue("fromDriver", fromDriverId).addValue("toDriver", toDriverId, Types.BIGINT)
                .addValue("reason", Rows.truncate(reason, 500), Types.NVARCHAR)
                .addValue("requestedBy", requestedBy, Types.BIGINT), Long.class);
    }

    public Optional<SwapRow> findSwap(long tenantId, long id) {
        return jdbc.queryForList(SWAP_SELECT + " WHERE (:tenantId = 0 OR q.tenant_id = :tenantId) AND q.id = :id", Map.of("tenantId", tenantId, "id", id))
                .stream().map(DispatchRepository::swap).findFirst();
    }

    public Page<SwapRow> searchSwaps(long tenantId, String status, Long driverId, int pageNumber, int pageSize) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId).addValue("status", status, Types.VARCHAR)
                .addValue("driverId", driverId, Types.BIGINT)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        String where = """
                 WHERE (:tenantId = 0 OR q.tenant_id = :tenantId) AND (:status IS NULL OR q.status = :status)
                   AND (:driverId IS NULL OR q.from_driver_id = :driverId OR q.to_driver_id = :driverId)
                """;
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.dispatch_swap_requests q" + where, p, Long.class);
        List<SwapRow> rows = jdbc.queryForList(SWAP_SELECT + where
                + " ORDER BY q.created_at DESC, q.id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(DispatchRepository::swap).toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    public boolean decideSwap(long tenantId, long id, String status, Long toDriverId, Long decidedBy, String note) {
        return jdbc.update("""
                UPDATE dbo.dispatch_swap_requests SET status = :status, to_driver_id = COALESCE(:toDriver, to_driver_id),
                       decided_by = :decidedBy, decided_at = :now, decision_note = :note
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND status = 'PENDING'
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("id", id).addValue("status", status, Types.VARCHAR)
                .addValue("toDriver", toDriverId, Types.BIGINT).addValue("decidedBy", decidedBy, Types.BIGINT)
                .addValue("note", Rows.truncate(note, 500), Types.NVARCHAR)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP)) > 0;
    }

    public void cancelPendingSwaps(long tenantId, long dispatchId) {
        jdbc.update("""
                UPDATE dbo.dispatch_swap_requests SET status = 'CANCELLED', decided_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND dispatch_id = :id AND status = 'PENDING'
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("id", dispatchId)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    private static MapSqlParameterSource values(long tenantId, Values v) {
        return new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", v.deviceId())
                .addValue("driverId", v.driverId()).addValue("title", v.title(), Types.NVARCHAR)
                .addValue("origin", v.origin(), Types.NVARCHAR).addValue("destination", v.destination(), Types.NVARCHAR)
                .addValue("routeNotes", v.routeNotes(), Types.NVARCHAR).addValue("instructions", v.instructions(), Types.NVARCHAR)
                .addValue("reporting", Times.utc(v.reportingTime()), Types.TIMESTAMP)
                .addValue("start", Times.utc(v.scheduledStart()), Types.TIMESTAMP)
                .addValue("end", Times.utc(v.scheduledEnd()), Types.TIMESTAMP);
    }

    private static Row row(Map<String, Object> r) {
        return new Row(Rows.id(r, "id"), Rows.id(r, "tenant_id"), Rows.id(r, "device_id"), Rows.str(r, "device_name"), Rows.str(r, "terminal_no"),
                Rows.id(r, "driver_id"), Rows.str(r, "driver_name"), Rows.lng(r, "driver_user_id"), Rows.str(r, "title"),
                Rows.str(r, "origin"), Rows.str(r, "destination"), Rows.str(r, "route_notes"), Rows.str(r, "instructions"),
                Rows.instant(r, "reporting_time"), Rows.instant(r, "scheduled_start"), Rows.instant(r, "scheduled_end"),
                Rows.str(r, "status"), Rows.str(r, "decline_reason"), Rows.str(r, "cancel_reason"),
                Rows.instant(r, "responded_at"), Rows.instant(r, "started_at"), Rows.instant(r, "completed_at"),
                Rows.lng(r, "created_by"), Rows.instant(r, "created_at"), Rows.instant(r, "updated_at"),
                Rows.lng(r, "pending_swap_id"));
    }

    private static SwapRow swap(Map<String, Object> r) {
        return new SwapRow(Rows.id(r, "id"), Rows.id(r, "dispatch_id"), Rows.str(r, "title"),
                Rows.instant(r, "scheduled_start"), Rows.instant(r, "scheduled_end"), Rows.id(r, "from_driver_id"),
                Rows.str(r, "from_name"), Rows.lng(r, "to_driver_id"), Rows.str(r, "to_name"), Rows.str(r, "reason"),
                Rows.str(r, "status"), Rows.lng(r, "requested_by"), Rows.str(r, "requested_by_name"),
                Rows.lng(r, "decided_by"), Rows.instant(r, "decided_at"), Rows.str(r, "decision_note"),
                Rows.instant(r, "created_at"));
    }
}
