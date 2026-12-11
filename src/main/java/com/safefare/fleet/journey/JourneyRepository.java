package com.safefare.fleet.journey;

import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.journey.JourneyMath.Pos;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Types;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** dbo.dispatch_trip_segments and dbo.dispatch_stops, plus the vendor trips and GPS points they are built from. */
@Repository
public class JourneyRepository {

    /** A vendor trip (dbo.trips, built from the vendor track); never modified here. end is null while it runs. */
    public record TripRef(long id, long deviceId, Instant start, Instant end, Double startLat, Double startLon,
                          Double endLat, Double endLon, BigDecimal distanceKm, int drivingSeconds) {
    }

    /**
     * A vendor trip associated with a dispatch. tripStartTime / tripEndTime: the vendor trip's own times;
     * coverageStart / coverageEnd: the part inside the dispatch (coverageEnd null while both are open).
     * countedDistanceKm: null when the part inside could not be isolated from GPS (distanceIsolated false).
     */
    public record SegmentRow(long id, long dispatchId, String dispatchTitle, String driverName, long tripId, long deviceId,
                             @Schema(allowableValues = {"LINKED", "PARTIAL", "REVIEW", "REJECTED"}) String status,
                             @Schema(allowableValues = {"TIME_OVERLAP", "ACTIVE_AT_START"}) String matchType,
                             boolean partial, Instant tripStartTime, Instant tripEndTime, Instant coverageStart,
                             Instant coverageEnd, BigDecimal countedDistanceKm, Integer countedSeconds,
                             boolean distanceIsolated, BigDecimal tripDistanceKm, String reviewReason, Long resolvedBy,
                             Instant resolvedAt, String resolutionNote, Instant createdAt, Instant updatedAt) {
    }

    /** Values written for one segment by the association. */
    record SegmentValues(long tripId, long deviceId, String status, String matchType, boolean partial,
                         Instant tripStart, Instant tripEnd, Instant coverageStart, Instant coverageEnd,
                         BigDecimal countedKm, Integer countedSeconds, boolean isolated, String reviewReason) {
    }

    /**
     * An interval between two consecutive trips of a dispatch. kind STOP: the vehicle stayed in one place;
     * TRACKING_GAP: no GPS evidence, or it moved without a recorded trip. status DETECTED until confirmed (with a
     * category) or rejected; OBSOLETE when a confirmed interval no longer exists after late trip data.
     */
    public record StopRow(long id, long dispatchId, long deviceId, long prevTripId, Long nextTripId, Instant startTime,
                          Instant endTime, int durationSeconds, Double lat, Double lon,
                          @Schema(allowableValues = {"GPS", "TRIP_END"}) String locationSource,
                          @Schema(allowableValues = {"STOP", "TRACKING_GAP"}) String kind,
                          @Schema(allowableValues = {"DETECTED", "CONFIRMED", "REJECTED", "OBSOLETE"}) String status,
                          @Schema(allowableValues = {"FOOD", "FUEL", "REST", "OTHER"}, nullable = true) String category,
                          int positionCount, Integer maxGapSeconds, Integer engineOffSeconds, Integer driftM,
                          String note, Long classifiedBy, Instant classifiedAt) {
    }

    record StopValues(long prevTripId, Long nextTripId, Instant start, Instant end, int durationSeconds,
                      JourneyMath.StopEvidence evidence) {
    }

    /** Another started dispatch of the same vehicle whose coverage overlaps a window. */
    record OverlapRef(long dispatchId, String title) {
    }

    private static final String SEGMENT_SELECT = """
            SELECT g.id, g.dispatch_id, s.title AS dispatch_title, r.name AS driver_name, g.trip_id, g.device_id, g.status,
                   g.match_type, g.is_partial, g.trip_start_time, g.trip_end_time, g.coverage_start, g.coverage_end,
                   g.counted_distance_km, g.counted_seconds, g.distance_isolated, t.distance_km AS trip_distance_km,
                   g.review_reason, g.resolved_by, g.resolved_at, g.resolution_note, g.created_at, g.updated_at
            FROM dbo.dispatch_trip_segments g
            JOIN dbo.dispatches s ON s.id = g.dispatch_id
            JOIN dbo.drivers r ON r.id = s.driver_id
            JOIN dbo.trips t ON t.id = g.trip_id
            """;

    private static final String STOP_SELECT = """
            SELECT id, dispatch_id, device_id, prev_trip_id, next_trip_id, start_time, end_time, duration_seconds, lat, lon,
                   location_source, kind, status, category, position_count, max_gap_seconds, engine_off_seconds, drift_m,
                   note, classified_by, classified_at
            FROM dbo.dispatch_stops
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public JourneyRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---- vendor trips and GPS -----------------------------------------------------------------------

    /**
     * Trips of the device overlapping [from, to); to null = still open (until now). A trip still running counts
     * even at the very moment from = now (the driver just pressed Start). Start order.
     */
    public List<TripRef> tripsOverlapping(long tenantId, long deviceId, Instant from, Instant to, Instant now) {
        return jdbc.queryForList("""
                SELECT id, device_id, start_time, end_time, start_lat, start_lon, end_lat, end_lon, distance_km, driving_seconds
                FROM dbo.trips
                WHERE tenant_id = :tenantId AND device_id = :deviceId
                  AND start_time < COALESCE(:to, :now)
                  AND (end_time > :from OR (end_time IS NULL AND :now >= :from))
                ORDER BY start_time, id
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", deviceId)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP)
                .addValue("now", Times.utc(now), Types.TIMESTAMP)).stream().map(JourneyRepository::trip).toList();
    }

    /** The device's trip that is still running (no end time), if any. */
    public Optional<TripRef> activeTrip(long tenantId, long deviceId) {
        return jdbc.queryForList("""
                SELECT TOP (1) id, device_id, start_time, end_time, start_lat, start_lon, end_lat, end_lon, distance_km,
                       driving_seconds
                FROM dbo.trips WHERE tenant_id = :tenantId AND device_id = :deviceId AND end_time IS NULL
                ORDER BY start_time DESC
                """, Map.of("tenantId", tenantId, "deviceId", deviceId)).stream().map(JourneyRepository::trip).findFirst();
    }

    /** Stored GPS points of the device in [from, to), time order, with the engine (ACC) flag. */
    public List<Pos> positions(long tenantId, long deviceId, Instant from, Instant to, int limit) {
        if (!to.isAfter(from)) {
            return List.of();
        }
        return jdbc.queryForList("""
                SELECT device_time, lat, lon, speed_kmh, acc_on FROM dbo.device_positions
                WHERE tenant_id = :tenantId AND device_id = :deviceId AND device_time >= :from AND device_time < :to
                ORDER BY device_time OFFSET 0 ROWS FETCH NEXT :limit ROWS ONLY
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", deviceId)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP)
                .addValue("limit", limit)).stream()
                .map(r -> new Pos(Rows.instant(r, "device_time"), Rows.dbl(r, "lat"), Rows.dbl(r, "lon"),
                        Rows.flt(r, "speed_kmh"), Rows.bool(r, "acc_on"))).toList();
    }

    /** Started dispatches (IN_PROGRESS / COMPLETED) of the vehicle, other than one, whose coverage overlaps [from, to). */
    public List<OverlapRef> overlappingDispatches(long tenantId, long deviceId, long excludeId, Instant from, Instant to,
                                                  Instant now) {
        return jdbc.queryForList("""
                SELECT id, title FROM dbo.dispatches
                WHERE tenant_id = :tenantId AND device_id = :deviceId AND id <> :id AND status IN ('IN_PROGRESS','COMPLETED')
                  AND COALESCE(driver_started_at, started_at) < :to
                  AND COALESCE(driver_completed_at, completed_at, :now) > :from
                ORDER BY id
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", deviceId).addValue("id", excludeId)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP)
                .addValue("now", Times.utc(now), Types.TIMESTAMP)).stream()
                .map(r -> new OverlapRef(Rows.id(r, "id"), Rows.str(r, "title"))).toList();
    }

    // ---- segments -----------------------------------------------------------------------------------

    public List<SegmentRow> segments(long tenantId, long dispatchId) {
        return jdbc.queryForList(SEGMENT_SELECT + " WHERE g.tenant_id = :tenantId AND g.dispatch_id = :id ORDER BY g.trip_start_time, g.id",
                Map.of("tenantId", tenantId, "id", dispatchId)).stream().map(JourneyRepository::segment).toList();
    }

    public Optional<SegmentRow> segment(long tenantId, long dispatchId, long segmentId) {
        return jdbc.queryForList(SEGMENT_SELECT + " WHERE g.tenant_id = :tenantId AND g.dispatch_id = :dispatchId AND g.id = :id",
                Map.of("tenantId", tenantId, "dispatchId", dispatchId, "id", segmentId)).stream()
                .map(JourneyRepository::segment).findFirst();
    }

    /** Segments waiting for a decision (status REVIEW), newest first. */
    public Page<SegmentRow> reviewSegments(long tenantId, int pageNumber, int pageSize) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        String where = " WHERE (:tenantId = 0 OR g.tenant_id = :tenantId) AND g.status = 'REVIEW'";
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.dispatch_trip_segments g" + where, p, Long.class);
        List<SegmentRow> rows = jdbc.queryForList(SEGMENT_SELECT + where
                + " ORDER BY g.created_at DESC, g.id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(JourneyRepository::segment).toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    /**
     * Inserts or refreshes one segment (one row per dispatch and trip, so repeated runs never duplicate). A segment a
     * user decided keeps that decision: REJECTED stays REJECTED, an accepted one follows LINKED / PARTIAL.
     */
    public void upsertSegment(long tenantId, long dispatchId, SegmentValues v, Instant now) {
        jdbc.update("""
                MERGE dbo.dispatch_trip_segments WITH (HOLDLOCK) AS t
                USING (SELECT :dispatchId AS dispatch_id, :tripId AS trip_id) AS s
                   ON t.dispatch_id = s.dispatch_id AND t.trip_id = s.trip_id
                WHEN MATCHED THEN UPDATE SET
                    status = CASE WHEN t.resolved_by IS NULL THEN :status
                                  WHEN t.status = 'REJECTED' THEN 'REJECTED'
                                  ELSE :acceptedStatus END,
                    review_reason = CASE WHEN t.resolved_by IS NULL THEN :reason ELSE t.review_reason END,
                    match_type = :matchType, is_partial = :partial, trip_start_time = :tripStart,
                    trip_end_time = :tripEnd, coverage_start = :coverageStart, coverage_end = :coverageEnd,
                    counted_distance_km = :km, counted_seconds = :seconds, distance_isolated = :isolated,
                    updated_at = :now
                WHEN NOT MATCHED THEN INSERT
                    (tenant_id, dispatch_id, trip_id, device_id, status, match_type, is_partial, trip_start_time,
                     trip_end_time, coverage_start, coverage_end, counted_distance_km, counted_seconds, distance_isolated,
                     review_reason, created_at, updated_at)
                VALUES (:tenantId, :dispatchId, :tripId, :deviceId, :status, :matchType, :partial, :tripStart, :tripEnd,
                        :coverageStart, :coverageEnd, :km, :seconds, :isolated, :reason, :now, :now);
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("dispatchId", dispatchId)
                .addValue("tripId", v.tripId()).addValue("deviceId", v.deviceId())
                .addValue("status", v.status(), Types.VARCHAR)
                .addValue("acceptedStatus", v.partial() ? "PARTIAL" : "LINKED", Types.VARCHAR)
                .addValue("matchType", v.matchType(), Types.VARCHAR).addValue("partial", v.partial(), Types.BIT)
                .addValue("tripStart", Times.utc(v.tripStart()), Types.TIMESTAMP)
                .addValue("tripEnd", Times.utc(v.tripEnd()), Types.TIMESTAMP)
                .addValue("coverageStart", Times.utc(v.coverageStart()), Types.TIMESTAMP)
                .addValue("coverageEnd", Times.utc(v.coverageEnd()), Types.TIMESTAMP)
                .addValue("km", v.countedKm(), Types.DECIMAL).addValue("seconds", v.countedSeconds(), Types.INTEGER)
                .addValue("isolated", v.isolated(), Types.BIT)
                .addValue("reason", Rows.truncate(v.reviewReason(), 300), Types.NVARCHAR)
                .addValue("now", Times.utc(now), Types.TIMESTAMP));
    }

    /** Removes undecided segments whose trip no longer overlaps the dispatch (trip rebuilt from late data). */
    public int deleteSegmentsExcept(long tenantId, long dispatchId, Collection<Long> keepTripIds) {
        return jdbc.update("""
                DELETE FROM dbo.dispatch_trip_segments
                WHERE tenant_id = :tenantId AND dispatch_id = :id AND resolved_by IS NULL AND trip_id NOT IN (:keep)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("id", dispatchId)
                .addValue("keep", keepTripIds.isEmpty() ? List.of(-1L) : keepTripIds));
    }

    /** A user's decision on a segment: LINKED / PARTIAL (accepted) or REJECTED. */
    public boolean resolveSegment(long tenantId, long dispatchId, long segmentId, String status, Long userId,
                                  String note) {
        return jdbc.update("""
                UPDATE dbo.dispatch_trip_segments SET status = :status, resolved_by = :userId, resolved_at = :now,
                       resolution_note = :note, updated_at = :now
                WHERE tenant_id = :tenantId AND dispatch_id = :dispatchId AND id = :id
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("dispatchId", dispatchId)
                .addValue("id", segmentId).addValue("status", status, Types.VARCHAR)
                .addValue("userId", userId, Types.BIGINT).addValue("note", Rows.truncate(note, 500), Types.NVARCHAR)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP)) > 0;
    }

    // ---- stops --------------------------------------------------------------------------------------

    public List<StopRow> stops(long tenantId, long dispatchId) {
        return jdbc.queryForList(STOP_SELECT + " WHERE tenant_id = :tenantId AND dispatch_id = :id ORDER BY start_time, id",
                Map.of("tenantId", tenantId, "id", dispatchId)).stream().map(JourneyRepository::stop).toList();
    }

    public Optional<StopRow> stop(long tenantId, long dispatchId, long stopId) {
        return jdbc.queryForList(STOP_SELECT + " WHERE tenant_id = :tenantId AND dispatch_id = :dispatchId AND id = :id",
                Map.of("tenantId", tenantId, "dispatchId", dispatchId, "id", stopId)).stream()
                .map(JourneyRepository::stop).findFirst();
    }

    /**
     * Inserts or refreshes the interval after one trip (one row per dispatch and previous trip). The detected values
     * are refreshed; a person's status, category and note are kept, and an OBSOLETE interval that is back is DETECTED.
     */
    public void upsertStop(long tenantId, long dispatchId, long deviceId, StopValues v, Instant now) {
        JourneyMath.StopEvidence e = v.evidence();
        jdbc.update("""
                MERGE dbo.dispatch_stops WITH (HOLDLOCK) AS t
                USING (SELECT :dispatchId AS dispatch_id, :prevTripId AS prev_trip_id) AS s
                   ON t.dispatch_id = s.dispatch_id AND t.prev_trip_id = s.prev_trip_id
                WHEN MATCHED THEN UPDATE SET
                    next_trip_id = :nextTripId, start_time = :start, end_time = :end, duration_seconds = :duration,
                    lat = :lat, lon = :lon, location_source = :source, kind = :kind,
                    status = CASE WHEN t.status = 'OBSOLETE' THEN 'DETECTED' ELSE t.status END,
                    position_count = :positions, max_gap_seconds = :maxGap, engine_off_seconds = :engineOff,
                    drift_m = :drift, updated_at = :now
                WHEN NOT MATCHED THEN INSERT
                    (tenant_id, dispatch_id, device_id, prev_trip_id, next_trip_id, start_time, end_time, duration_seconds,
                     lat, lon, location_source, kind, status, position_count, max_gap_seconds, engine_off_seconds, drift_m,
                     created_at, updated_at)
                VALUES (:tenantId, :dispatchId, :deviceId, :prevTripId, :nextTripId, :start, :end, :duration, :lat, :lon,
                        :source, :kind, 'DETECTED', :positions, :maxGap, :engineOff, :drift, :now, :now);
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("dispatchId", dispatchId)
                .addValue("deviceId", deviceId).addValue("prevTripId", v.prevTripId())
                .addValue("nextTripId", v.nextTripId(), Types.BIGINT)
                .addValue("start", Times.utc(v.start()), Types.TIMESTAMP).addValue("end", Times.utc(v.end()), Types.TIMESTAMP)
                .addValue("duration", v.durationSeconds()).addValue("lat", e.lat(), Types.DOUBLE)
                .addValue("lon", e.lon(), Types.DOUBLE).addValue("source", e.locationSource(), Types.VARCHAR)
                .addValue("kind", e.kind().name(), Types.VARCHAR).addValue("positions", e.positionCount())
                .addValue("maxGap", e.maxGapSeconds(), Types.INTEGER).addValue("engineOff", e.engineOffSeconds(), Types.INTEGER)
                .addValue("drift", e.driftM(), Types.INTEGER).addValue("now", Times.utc(now), Types.TIMESTAMP));
    }

    /**
     * Intervals no longer between two trips of the dispatch (late or rebuilt trip data): undecided ones are removed,
     * ones a person classified become OBSOLETE so their answer is not lost.
     */
    public void retireStopsExcept(long tenantId, long dispatchId, Collection<Long> keepPrevTripIds, Instant now) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId).addValue("id", dispatchId)
                .addValue("keep", keepPrevTripIds.isEmpty() ? List.of(-1L) : keepPrevTripIds)
                .addValue("now", Times.utc(now), Types.TIMESTAMP);
        jdbc.update("""
                DELETE FROM dbo.dispatch_stops
                WHERE tenant_id = :tenantId AND dispatch_id = :id AND classified_by IS NULL AND prev_trip_id NOT IN (:keep)
                """, p);
        jdbc.update("""
                UPDATE dbo.dispatch_stops SET status = 'OBSOLETE', updated_at = :now
                WHERE tenant_id = :tenantId AND dispatch_id = :id AND classified_by IS NOT NULL AND status <> 'OBSOLETE'
                  AND prev_trip_id NOT IN (:keep)
                """, p);
    }

    /** A person confirms (with a category) or rejects a detected interval. */
    public boolean classifyStop(long tenantId, long dispatchId, long stopId, String status, String category,
                                String note, long userId) {
        return jdbc.update("""
                UPDATE dbo.dispatch_stops SET status = :status, category = :category, note = COALESCE(:note, note),
                       classified_by = :userId, classified_at = :now, updated_at = :now
                WHERE tenant_id = :tenantId AND dispatch_id = :dispatchId AND id = :id AND status <> 'OBSOLETE'
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("dispatchId", dispatchId).addValue("id", stopId)
                .addValue("status", status, Types.VARCHAR).addValue("category", category, Types.VARCHAR)
                .addValue("note", Rows.truncate(note, 500), Types.NVARCHAR).addValue("userId", userId)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP)) > 0;
    }

    // ---- mapping ------------------------------------------------------------------------------------

    private static TripRef trip(Map<String, Object> r) {
        Integer driving = Rows.integer(r, "driving_seconds");
        return new TripRef(Rows.id(r, "id"), Rows.id(r, "device_id"), Rows.instant(r, "start_time"),
                Rows.instant(r, "end_time"), Rows.dbl(r, "start_lat"), Rows.dbl(r, "start_lon"), Rows.dbl(r, "end_lat"),
                Rows.dbl(r, "end_lon"), Rows.decimal(r, "distance_km"), driving == null ? 0 : driving);
    }

    private static SegmentRow segment(Map<String, Object> r) {
        return new SegmentRow(Rows.id(r, "id"), Rows.id(r, "dispatch_id"), Rows.str(r, "dispatch_title"),
                Rows.str(r, "driver_name"), Rows.id(r, "trip_id"), Rows.id(r, "device_id"), Rows.str(r, "status"),
                Rows.str(r, "match_type"), Boolean.TRUE.equals(Rows.bool(r, "is_partial")),
                Rows.instant(r, "trip_start_time"), Rows.instant(r, "trip_end_time"), Rows.instant(r, "coverage_start"),
                Rows.instant(r, "coverage_end"), Rows.decimal(r, "counted_distance_km"), Rows.integer(r, "counted_seconds"),
                Boolean.TRUE.equals(Rows.bool(r, "distance_isolated")), Rows.decimal(r, "trip_distance_km"),
                Rows.str(r, "review_reason"), Rows.lng(r, "resolved_by"), Rows.instant(r, "resolved_at"),
                Rows.str(r, "resolution_note"), Rows.instant(r, "created_at"), Rows.instant(r, "updated_at"));
    }

    private static StopRow stop(Map<String, Object> r) {
        return new StopRow(Rows.id(r, "id"), Rows.id(r, "dispatch_id"), Rows.id(r, "device_id"), Rows.id(r, "prev_trip_id"),
                Rows.lng(r, "next_trip_id"), Rows.instant(r, "start_time"), Rows.instant(r, "end_time"),
                Rows.count(r, "duration_seconds"), Rows.dbl(r, "lat"), Rows.dbl(r, "lon"), Rows.str(r, "location_source"),
                Rows.str(r, "kind"), Rows.str(r, "status"), Rows.str(r, "category"), Rows.count(r, "position_count"),
                Rows.integer(r, "max_gap_seconds"), Rows.integer(r, "engine_off_seconds"), Rows.integer(r, "drift_m"),
                Rows.str(r, "note"), Rows.lng(r, "classified_by"), Rows.instant(r, "classified_at"));
    }
}
