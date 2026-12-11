package com.safefare.fleet.dispatch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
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

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<Waypoint>> WAYPOINTS = new TypeReference<>() { };

    /** An intermediate stop on the planned route, in travel order. */
    public record Waypoint(@NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
                           @NotNull @DecimalMin("-180") @DecimalMax("180") Double lon,
                           @Size(max = 300) String address, @Size(max = 300) String placeId) {
    }

    /** waypointsJson: the waypoints as a JSON array (null when none). */
    public record Values(long deviceId, long driverId, String title, String origin, String destination, String routeNotes,
                         String instructions, Instant reportingTime, Instant scheduledStart, Instant scheduledEnd,
                         Double originLat, Double originLon, Integer originRadiusM, Double destinationLat,
                         Double destinationLon, Integer destinationRadiusM, String originPlaceId,
                         String destinationPlaceId, String waypointsJson, String routePolyline,
                         Integer estimatedDistanceM, Integer estimatedDurationS, Integer destinationDwellS) {

        /** GPS automation needs both points. */
        boolean hasGpsPoints() {
            return originLat != null && originLon != null && destinationLat != null && destinationLon != null;
        }
    }

    /**
     * A dispatch: one From-To journey, which is also its Master Trip (masterTripId = id). origin / destination are the
     * From / To addresses. startedAt / completedAt: the first start / completion; driverStartedAt / systemStartedAt
     * (GPS departure) and driverCompletedAt / systemCompletedAt (GPS arrival) are recorded separately and never
     * overwritten. startMethod / completionMethod: what changed the status. shiftId: the driver shift it was started
     * in. arrivalStatus: DETECTED when GPS found the vehicle at the destination (the dispatch stays IN_PROGRESS until
     * the driver completes it), NOT_YET when the driver answered Not yet, CONFIRMED when the driver completed it after
     * a detected arrival.
     */
    public record Row(long id, long tenantId, long deviceId, String deviceName, String terminalNo, long driverId, String driverName,
                      Long driverUserId, String title, String origin, String destination, String routeNotes,
                      String instructions, Instant reportingTime, Instant scheduledStart, Instant scheduledEnd,
                      @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"ASSIGNED", "ACCEPTED", "DECLINED", "IN_PROGRESS", "COMPLETED", "CANCELLED"})
                      String status, String declineReason, String cancelReason, Instant respondedAt, Instant startedAt,
                      Instant completedAt, Long createdBy, Instant createdAt, Instant updatedAt, Long pendingSwapRequestId,
                      Double originLat, Double originLon, Integer originRadiusM, Double destinationLat,
                      Double destinationLon, Integer destinationRadiusM, Instant driverStartedAt,
                      Instant systemStartedAt, Instant driverCompletedAt, Instant systemCompletedAt,
                      @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"MANUAL", "GPS_AUTO"}) String startMethod,
                      @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"MANUAL", "GPS_AUTO"}) String completionMethod,
                      @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"PENDING", "AT_ORIGIN", "DEPARTED", "ARRIVING", "ARRIVED", "NOT_REACHED", "NO_LOCATION"})
                      String gpsStatus, Instant gpsCheckedAt, Long shiftId, String originPlaceId,
                      String destinationPlaceId, List<Waypoint> waypoints, String routePolyline,
                      Integer estimatedDistanceM, Integer estimatedDurationS,
                      @Schema(description = "Seconds inside the destination zone before an arrival is detected (null = server default)")
                      Integer destinationDwellSeconds,
                      @Schema(allowableValues = {"DETECTED", "NOT_YET", "CONFIRMED"}, nullable = true,
                              description = "null until GPS detects the arrival")
                      String arrivalStatus, Instant arrivalDetectedAt, Instant arrivalNotifiedAt,
                      Instant arrivalRespondedAt) {

        public boolean hasGpsPoints() {
            return originLat != null && originLon != null && destinationLat != null && destinationLon != null;
        }

        /** Journey start: GPS departure, else the driver's start, else started_at (null when not started). */
        public Instant journeyStart() {
            return systemStartedAt != null ? systemStartedAt : driverStartedAt != null ? driverStartedAt : startedAt;
        }

        /** Journey end: GPS arrival, else the driver's completion, else completed_at (null while open). */
        public Instant journeyEnd() {
            return systemCompletedAt != null ? systemCompletedAt
                    : driverCompletedAt != null ? driverCompletedAt : completedAt;
        }

        /** Start of dispatch reporting coverage: the driver's Start Trip, else started_at (null when not started). */
        public Instant coverageStart() {
            return driverStartedAt != null ? driverStartedAt : startedAt;
        }

        /** End of dispatch reporting coverage: the driver's completion, else completed_at (null while open). */
        public Instant coverageEnd() {
            return driverCompletedAt != null ? driverCompletedAt : completedAt;
        }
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
                       AS pending_swap_id,
                   s.origin_lat, s.origin_lon, s.origin_radius_m, s.destination_lat, s.destination_lon,
                   s.destination_radius_m, s.driver_started_at, s.system_started_at, s.driver_completed_at,
                   s.system_completed_at, s.start_method, s.completion_method, s.gps_status, s.gps_checked_at,
                   s.shift_id, s.origin_place_id, s.destination_place_id, s.waypoints, s.route_polyline,
                   s.estimated_distance_m, s.estimated_duration_s, s.destination_dwell_s, s.arrival_status,
                   s.arrival_detected_at, s.arrival_notified_at, s.arrival_responded_at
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

    /** Dispatches whose scheduled period overlaps [from, to); with shiftId, only the dispatches of that shift. */
    public Page<Row> search(long tenantId, Instant from, Instant to, List<String> statuses, Long driverId, Long deviceId,
                            Long shiftId, int pageNumber, int pageSize) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP)
                .addValue("statusAll", statuses == null || statuses.isEmpty(), Types.BIT)
                .addValue("statuses", statuses == null || statuses.isEmpty() ? List.of("") : statuses)
                .addValue("driverId", driverId, Types.BIGINT).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("shiftId", shiftId, Types.BIGINT)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        String where = """
                 WHERE (:tenantId = 0 OR s.tenant_id = :tenantId) AND s.scheduled_start < :to AND s.scheduled_end > :from
                   AND (:statusAll = 1 OR s.status IN (:statuses))
                   AND (:driverId IS NULL OR s.driver_id = :driverId) AND (:deviceId IS NULL OR s.device_id = :deviceId)
                   AND (:shiftId IS NULL OR s.shift_id = :shiftId)
                """;
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.dispatches s" + where, p, Long.class);
        List<Row> rows = jdbc.queryForList(SELECT + where
                + " ORDER BY s.scheduled_start, s.id OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(DispatchRepository::row).toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    /** Trip stage on the mobile app: CURRENT (in progress), UPCOMING (assigned / accepted, not yet over), COMPLETED. */
    public enum Stage { CURRENT, UPCOMING, COMPLETED }

    /**
     * Dispatches of one stage. CURRENT: IN_PROGRESS, latest start first (from / to ignored). UPCOMING: ASSIGNED or
     * ACCEPTED, ending after {@code now} and starting before {@code to}, soonest first. COMPLETED: COMPLETED with
     * completed_at in [from, to), latest first.
     */
    public Page<Row> searchStage(long tenantId, Stage stage, Instant now, Instant from, Instant to, Long driverId,
                                 Long deviceId, int pageNumber, int pageSize) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("now", Times.utc(now), Types.TIMESTAMP)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP)
                .addValue("driverId", driverId, Types.BIGINT).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        String stageWhere = switch (stage) {
            case CURRENT -> " AND s.status = 'IN_PROGRESS'";
            case UPCOMING -> " AND s.status IN ('ASSIGNED','ACCEPTED') AND s.scheduled_end > :now AND s.scheduled_start < :to";
            case COMPLETED -> " AND s.status = 'COMPLETED' AND s.completed_at >= :from AND s.completed_at < :to";
        };
        String order = switch (stage) {
            case CURRENT -> " ORDER BY COALESCE(s.started_at, s.scheduled_start) DESC, s.id DESC";
            case UPCOMING -> " ORDER BY s.scheduled_start, s.id";
            case COMPLETED -> " ORDER BY s.completed_at DESC, s.id DESC";
        };
        String where = """
                 WHERE (:tenantId = 0 OR s.tenant_id = :tenantId)
                   AND (:driverId IS NULL OR s.driver_id = :driverId) AND (:deviceId IS NULL OR s.device_id = :deviceId)
                """ + stageWhere;
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.dispatches s" + where, p, Long.class);
        List<Row> rows = jdbc.queryForList(SELECT + where + order + " OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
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
                                            instructions, reporting_time, scheduled_start, scheduled_end, status, created_by,
                                            origin_lat, origin_lon, origin_radius_m, destination_lat, destination_lon,
                                            destination_radius_m, gps_status, origin_place_id, destination_place_id,
                                            waypoints, route_polyline, estimated_distance_m, estimated_duration_s,
                                            destination_dwell_s)
                OUTPUT inserted.id
                VALUES (:tenantId, :deviceId, :driverId, :title, :origin, :destination, :routeNotes, :instructions,
                        :reporting, :start, :end, 'ASSIGNED', :createdBy, :originLat, :originLon, :originRadius,
                        :destLat, :destLon, :destRadius, :gpsStatus, :originPlaceId, :destPlaceId, :waypoints,
                        :polyline, :estDistance, :estDuration, :destDwell)
                """, values(tenantId, v).addValue("createdBy", createdBy, Types.BIGINT), Long.class);
    }

    /**
     * Replaces the plan and sends it back to the driver (status ASSIGNED). Only allowed before the start, so the GPS
     * detection restarts from PENDING (or NO_LOCATION without both points).
     */
    public void update(long tenantId, long id, Values v) {
        jdbc.update("""
                UPDATE dbo.dispatches SET device_id = :deviceId, driver_id = :driverId, title = :title, origin = :origin,
                       destination = :destination, route_notes = :routeNotes, instructions = :instructions,
                       reporting_time = :reporting, scheduled_start = :start, scheduled_end = :end, status = 'ASSIGNED',
                       decline_reason = NULL, responded_at = NULL, updated_at = :now,
                       origin_lat = :originLat, origin_lon = :originLon, origin_radius_m = :originRadius,
                       destination_lat = :destLat, destination_lon = :destLon, destination_radius_m = :destRadius,
                       gps_status = :gpsStatus, gps_checked_at = NULL, origin_place_id = :originPlaceId,
                       destination_place_id = :destPlaceId, waypoints = :waypoints, route_polyline = :polyline,
                       estimated_distance_m = :estDistance, estimated_duration_s = :estDuration,
                       destination_dwell_s = :destDwell, arrival_status = NULL, arrival_detected_at = NULL,
                       arrival_notified_at = NULL, arrival_responded_at = NULL
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id
                """, values(tenantId, v).addValue("id", id).addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    // ---- master trip: driver / GPS timestamps -------------------------------------------------------

    /** Records the driver's manual start once (after the status moved, or on a GPS-started dispatch). */
    public boolean recordDriverStart(long tenantId, long id, Instant at) {
        return jdbc.update("""
                UPDATE dbo.dispatches SET driver_started_at = :at, start_method = COALESCE(start_method, 'MANUAL'),
                       updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND driver_started_at IS NULL
                """, stamp(tenantId, id, at)) > 0;
    }

    /** Records the driver's manual completion once (after the status moved, or on a GPS-completed dispatch). */
    public boolean recordDriverCompletion(long tenantId, long id, Instant at) {
        return jdbc.update("""
                UPDATE dbo.dispatches SET driver_completed_at = :at,
                       completion_method = COALESCE(completion_method, 'MANUAL'), updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND driver_completed_at IS NULL
                """, stamp(tenantId, id, at)) > 0;
    }

    /** Accepting a dispatch GPS already started: only the response time is recorded, the status stays. */
    public boolean recordLateAcceptance(long tenantId, long id) {
        return jdbc.update("""
                UPDATE dbo.dispatches SET responded_at = :at, updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND status = 'IN_PROGRESS'
                  AND start_method = 'GPS_AUTO' AND responded_at IS NULL
                """, stamp(tenantId, id, Times.now())) > 0;
    }

    /** GPS departure on a dispatch the driver already started: only the system time is recorded. */
    public boolean recordSystemStart(long tenantId, long id, Instant at) {
        return jdbc.update("""
                UPDATE dbo.dispatches SET system_started_at = :at,
                       gps_status = CASE WHEN gps_status IN ('PENDING','AT_ORIGIN') THEN 'DEPARTED' ELSE gps_status END,
                       updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND system_started_at IS NULL
                """, stamp(tenantId, id, at)) > 0;
    }

    /** GPS arrival on a dispatch the driver already completed: only the system time. */
    public boolean recordSystemCompletion(long tenantId, long id, Instant at) {
        return jdbc.update("""
                UPDATE dbo.dispatches SET system_completed_at = :at, gps_status = 'ARRIVED', updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND system_completed_at IS NULL
                """, stamp(tenantId, id, at)) > 0;
    }

    /** Detection progress; returns false when the status was already this value (only the check time moves). */
    public boolean setGpsStatus(long tenantId, long id, String gpsStatus) {
        MapSqlParameterSource p = stamp(tenantId, id, Times.now()).addValue("gps", gpsStatus, Types.VARCHAR);
        int changed = jdbc.update("""
                UPDATE dbo.dispatches SET gps_status = :gps, gps_checked_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND (gps_status IS NULL OR gps_status <> :gps)
                """, p);
        if (changed == 0) {
            jdbc.update("UPDATE dbo.dispatches SET gps_checked_at = :now WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id", p);
        }
        return changed > 0;
    }

    /**
     * Dispatches the GPS job evaluates (all tenants): not yet started ones with both points whose window is near;
     * IN_PROGRESS ones scheduled to end after {@code inProgressFloor}; COMPLETED ones completed after
     * {@code completedFloor} (late GPS arrival, late GPS trips).
     */
    public List<Row> gpsCandidates(Instant startHorizon, Instant notStartedFloor, Instant inProgressFloor,
                                   Instant completedFloor, int limit) {
        return jdbc.queryForList(SELECT + """
                 WHERE (s.status IN ('ASSIGNED','ACCEPTED') AND s.origin_lat IS NOT NULL AND s.destination_lat IS NOT NULL
                        AND s.scheduled_start <= :horizon AND s.scheduled_end >= :notStartedFloor)
                    OR (s.status = 'IN_PROGRESS' AND s.scheduled_end >= :inProgressFloor)
                    OR (s.status = 'COMPLETED' AND s.completed_at >= :completedFloor)
                 ORDER BY s.scheduled_start, s.id OFFSET 0 ROWS FETCH NEXT :limit ROWS ONLY
                """, new MapSqlParameterSource().addValue("horizon", Times.utc(startHorizon), Types.TIMESTAMP)
                .addValue("notStartedFloor", Times.utc(notStartedFloor), Types.TIMESTAMP)
                .addValue("inProgressFloor", Times.utc(inProgressFloor), Types.TIMESTAMP)
                .addValue("completedFloor", Times.utc(completedFloor), Types.TIMESTAMP)
                .addValue("limit", limit)).stream().map(DispatchRepository::row).toList();
    }

    // ---- shift and arrival ----------------------------------------------------------------------------

    /** Links a started dispatch to the driver's shift (once). */
    public boolean attachShift(long tenantId, long id, long shiftId) {
        return jdbc.update("""
                UPDATE dbo.dispatches SET shift_id = :shiftId, updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND shift_id IS NULL
                """, stamp(tenantId, id, Times.now()).addValue("shiftId", shiftId)) > 0;
    }

    /** The driver's dispatches that are IN_PROGRESS, latest start first. */
    public List<Row> inProgressOfDriver(long tenantId, long driverId) {
        return jdbc.queryForList(SELECT + """
                 WHERE (:tenantId = 0 OR s.tenant_id = :tenantId) AND s.driver_id = :driverId AND s.status = 'IN_PROGRESS'
                 ORDER BY COALESCE(s.started_at, s.scheduled_start) DESC, s.id DESC
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("driverId", driverId))
                .stream().map(DispatchRepository::row).toList();
    }

    /** Dispatches started in the shift, in start order. */
    public List<Row> ofShift(long tenantId, long shiftId) {
        return jdbc.queryForList(SELECT + """
                 WHERE (:tenantId = 0 OR s.tenant_id = :tenantId) AND s.shift_id = :shiftId
                 ORDER BY COALESCE(s.driver_started_at, s.started_at, s.scheduled_start), s.id
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("shiftId", shiftId))
                .stream().map(DispatchRepository::row).toList();
    }

    /**
     * GPS arrival on an IN_PROGRESS dispatch: arrival_status DETECTED (the status stays IN_PROGRESS), the GPS arrival
     * time and gps_status ARRIVED. Guarded, so the driver is asked once per detected arrival; after Not yet only an
     * arrival that began later counts.
     */
    public boolean recordArrival(long tenantId, long id, Instant at) {
        return jdbc.update("""
                UPDATE dbo.dispatches SET arrival_status = 'DETECTED', arrival_detected_at = :at, arrival_notified_at = :now,
                       system_completed_at = COALESCE(system_completed_at, :at), gps_status = 'ARRIVED', updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND status = 'IN_PROGRESS'
                  AND (arrival_status IS NULL OR (arrival_status = 'NOT_YET' AND arrival_responded_at < :at))
                """, stamp(tenantId, id, at)) > 0;
    }

    /** The driver answered Not yet to a detected arrival: detection continues for a later arrival. */
    public boolean arrivalNotYet(long tenantId, long id) {
        return jdbc.update("""
                UPDATE dbo.dispatches SET arrival_status = 'NOT_YET', arrival_responded_at = :now, gps_status = 'ARRIVING',
                       updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND status = 'IN_PROGRESS'
                  AND arrival_status = 'DETECTED'
                """, stamp(tenantId, id, Times.now())) > 0;
    }

    /** The driver completed the dispatch after an arrival was detected. */
    public boolean confirmArrival(long tenantId, long id) {
        return jdbc.update("""
                UPDATE dbo.dispatches SET arrival_status = 'CONFIRMED', arrival_responded_at = :now, updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND arrival_status IN ('DETECTED','NOT_YET')
                """, stamp(tenantId, id, Times.now())) > 0;
    }

    // ---- master trip: GPS trips (dbo.trips.dispatch_id) ---------------------------------------------

    /**
     * Links the device's GPS trips overlapping [from, to) (open trips run until now) to the dispatch and unlinks the
     * ones no longer overlapping. A trip already linked to another dispatch keeps that link. Returns trips linked.
     */
    public int linkTrips(long tenantId, long dispatchId, long deviceId, Instant from, Instant to, Instant now) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId).addValue("id", dispatchId)
                .addValue("deviceId", deviceId).addValue("from", Times.utc(from), Types.TIMESTAMP)
                .addValue("to", Times.utc(to), Types.TIMESTAMP).addValue("now", Times.utc(now), Types.TIMESTAMP);
        jdbc.update("""
                UPDATE dbo.trips SET dispatch_id = NULL
                WHERE tenant_id = :tenantId AND dispatch_id = :id
                  AND NOT (device_id = :deviceId AND start_time < :to AND COALESCE(end_time, :now) > :from)
                """, p);
        return jdbc.update("""
                UPDATE dbo.trips SET dispatch_id = :id
                WHERE tenant_id = :tenantId AND device_id = :deviceId AND dispatch_id IS NULL
                  AND start_time < :to AND COALESCE(end_time, :now) > :from
                """, p);
    }

    /** Removes every GPS trip link of the dispatch (plan edited before the start). */
    public void unlinkTrips(long tenantId, long dispatchId) {
        jdbc.update("UPDATE dbo.trips SET dispatch_id = NULL WHERE tenant_id = :tenantId AND dispatch_id = :id",
                Map.of("tenantId", tenantId, "id", dispatchId));
    }

    private static MapSqlParameterSource stamp(long tenantId, long id, Instant at) {
        return new MapSqlParameterSource("tenantId", tenantId).addValue("id", id)
                .addValue("at", Times.utc(at), Types.TIMESTAMP).addValue("now", Times.utc(Times.now()), Types.TIMESTAMP);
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
                .addValue("end", Times.utc(v.scheduledEnd()), Types.TIMESTAMP)
                .addValue("originLat", v.originLat(), Types.DOUBLE).addValue("originLon", v.originLon(), Types.DOUBLE)
                .addValue("originRadius", v.originRadiusM(), Types.INTEGER)
                .addValue("destLat", v.destinationLat(), Types.DOUBLE).addValue("destLon", v.destinationLon(), Types.DOUBLE)
                .addValue("destRadius", v.destinationRadiusM(), Types.INTEGER)
                .addValue("gpsStatus", v.hasGpsPoints() ? "PENDING" : "NO_LOCATION", Types.VARCHAR)
                .addValue("originPlaceId", v.originPlaceId(), Types.VARCHAR)
                .addValue("destPlaceId", v.destinationPlaceId(), Types.VARCHAR)
                .addValue("waypoints", v.waypointsJson(), Types.NVARCHAR)
                .addValue("polyline", v.routePolyline(), Types.NVARCHAR)
                .addValue("estDistance", v.estimatedDistanceM(), Types.INTEGER)
                .addValue("estDuration", v.estimatedDurationS(), Types.INTEGER)
                .addValue("destDwell", v.destinationDwellS(), Types.INTEGER);
    }

    /** The waypoints as stored JSON (null for none). */
    public static String waypointsJson(List<Waypoint> waypoints) {
        if (waypoints == null || waypoints.isEmpty()) {
            return null;
        }
        try {
            return JSON.writeValueAsString(waypoints);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<Waypoint> waypoints(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return JSON.readValue(json, WAYPOINTS);
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    private static Row row(Map<String, Object> r) {
        return new Row(Rows.id(r, "id"), Rows.id(r, "tenant_id"), Rows.id(r, "device_id"), Rows.str(r, "device_name"), Rows.str(r, "terminal_no"),
                Rows.id(r, "driver_id"), Rows.str(r, "driver_name"), Rows.lng(r, "driver_user_id"), Rows.str(r, "title"),
                Rows.str(r, "origin"), Rows.str(r, "destination"), Rows.str(r, "route_notes"), Rows.str(r, "instructions"),
                Rows.instant(r, "reporting_time"), Rows.instant(r, "scheduled_start"), Rows.instant(r, "scheduled_end"),
                Rows.str(r, "status"), Rows.str(r, "decline_reason"), Rows.str(r, "cancel_reason"),
                Rows.instant(r, "responded_at"), Rows.instant(r, "started_at"), Rows.instant(r, "completed_at"),
                Rows.lng(r, "created_by"), Rows.instant(r, "created_at"), Rows.instant(r, "updated_at"),
                Rows.lng(r, "pending_swap_id"), Rows.dbl(r, "origin_lat"), Rows.dbl(r, "origin_lon"),
                Rows.integer(r, "origin_radius_m"), Rows.dbl(r, "destination_lat"), Rows.dbl(r, "destination_lon"),
                Rows.integer(r, "destination_radius_m"), Rows.instant(r, "driver_started_at"),
                Rows.instant(r, "system_started_at"), Rows.instant(r, "driver_completed_at"),
                Rows.instant(r, "system_completed_at"), Rows.str(r, "start_method"), Rows.str(r, "completion_method"),
                Rows.str(r, "gps_status"), Rows.instant(r, "gps_checked_at"), Rows.lng(r, "shift_id"),
                Rows.str(r, "origin_place_id"), Rows.str(r, "destination_place_id"), waypoints(Rows.str(r, "waypoints")),
                Rows.str(r, "route_polyline"), Rows.integer(r, "estimated_distance_m"),
                Rows.integer(r, "estimated_duration_s"), Rows.integer(r, "destination_dwell_s"),
                Rows.str(r, "arrival_status"), Rows.instant(r, "arrival_detected_at"),
                Rows.instant(r, "arrival_notified_at"), Rows.instant(r, "arrival_responded_at"));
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
