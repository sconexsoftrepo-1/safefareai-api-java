package com.safefare.fleet.trip;

import com.safefare.fleet.alert.AlertSql;
import com.safefare.fleet.asset.Device;
import com.safefare.fleet.common.api.DataSourceInfo.Source;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.monitor.TrackService;
import com.safefare.fleet.monitor.TrackService.PositionFilter;
import com.safefare.fleet.monitor.TrackService.TrackDto;
import com.safefare.fleet.monitor.TrackService.TrackPointDto;
import com.safefare.fleet.vendor.VendorProperties;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Builds dbo.trips from the vendor track (3.2) of a linked device, so trip lists and dashboard distance follow the
 * vehicle without manual entry. A trip starts at the first moving point and ends at the last moving point before the
 * vehicle stands still (or stops reporting) for {@link #STOP_GAP}; a trip whose last movement is more recent than
 * that is still in progress (no end time) and is updated on the next run.
 * <p>
 * Each run continues from the device's latest trip: from the start of an open trip, otherwise just after the end of
 * the last one, but never further back than the given floor. Trips are matched by (device, start time); a trip that
 * would overlap an existing trip (e.g. one entered manually) is not written.
 */
@Service
public class TripBuilder {

    /** Speed at or above which a point counts as moving; below it is GPS drift or idling. */
    static final float MOVING_KMH = 5f;
    /** Standing still (or no points) for this long ends a trip. */
    static final Duration STOP_GAP = Duration.ofMinutes(5);
    /** Standing still for at least this long inside a trip counts as a stop. */
    static final Duration MIN_STOP = Duration.ofMinutes(1);
    /** Shorter movements are drift or manoeuvring, not trips. */
    static final double MIN_TRIP_KM = 0.2;
    /** Steps implying a faster speed are GPS jumps and add no distance. */
    static final double MAX_STEP_KMH = 250;

    record Point(Instant time, double lat, double lon, float speedKmh) {
        boolean moving() {
            return speedKmh >= MOVING_KMH;
        }
    }

    /** One detected trip; {@code end} is null while it is in progress. */
    record Segment(Instant start, Instant end, Point first, Point last, BigDecimal distanceKm, int drivingSeconds,
                   int idleSeconds, float maxSpeedKmh, Float avgSpeedKmh, int stopCount) {
    }

    private final TrackService tracks;
    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final VendorProperties vendor;

    public TripBuilder(TrackService tracks, NamedParameterJdbcTemplate jdbc, TransactionTemplate tx,
                       VendorProperties vendor) {
        this.tracks = tracks;
        this.jdbc = jdbc;
        this.tx = tx;
        this.vendor = vendor;
    }

    /**
     * Fetches the device's vendor track since its latest trip and stores the trips found in it. Nothing is written
     * when the vendor does not answer (local positions may hold points from other sources). Returns the number of
     * trips inserted or updated.
     */
    public int build(long tenantId, Device device, Instant floor) {
        Instant now = Times.now();
        Instant from = from(tenantId, device.getId(), floor, now);
        if (!from.plus(MIN_STOP).isBefore(now)) {
            return 0;
        }
        Sourced<TrackDto> track = tracks.track(tenantId, device.getId(), from, now, false, 0, PositionFilter.LOCATED);
        if (track.info().source() != Source.VENDOR || track.data().points().isEmpty()) {
            return 0;
        }
        List<Segment> segments = segments(points(track.data().points()), now);
        Integer written = tx.execute(status -> {
            int n = 0;
            for (Segment s : segments) {
                n += save(tenantId, device.getId(), s, now);
            }
            return n;
        });
        return written == null ? 0 : written;
    }

    /** Start of an open trip, else just after the latest trip, bounded by the floor and the vendor's track range. */
    private Instant from(long tenantId, long deviceId, Instant floor, Instant now) {
        List<Map<String, Object>> latest = jdbc.queryForList("""
                SELECT TOP (1) start_time, end_time FROM dbo.trips
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :deviceId ORDER BY start_time DESC
                """, Map.of("tenantId", tenantId, "deviceId", deviceId));
        Instant from = floor;
        if (!latest.isEmpty()) {
            Instant start = Times.fromJdbc(latest.get(0).get("start_time"));
            Instant end = Times.fromJdbc(latest.get(0).get("end_time"));
            // An open trip is rebuilt from its start even before the floor, so it is closed eventually.
            from = end == null ? start : max(end.plusSeconds(1), floor);
        }
        return max(from, now.minus(vendor.maxTrackRange()));
    }

    private int save(long tenantId, long deviceId, Segment s, Instant now) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("start", Times.utc(s.start()), Types.TIMESTAMP)
                .addValue("end", Times.utc(s.end()), Types.TIMESTAMP)
                .addValue("now", Times.utc(now), Types.TIMESTAMP)
                .addValue("startLat", s.first().lat(), Types.DOUBLE).addValue("startLon", s.first().lon(), Types.DOUBLE)
                .addValue("endLat", s.last().lat(), Types.DOUBLE).addValue("endLon", s.last().lon(), Types.DOUBLE)
                .addValue("distance", s.distanceKm(), Types.DECIMAL)
                .addValue("driving", s.drivingSeconds(), Types.INTEGER).addValue("idle", s.idleSeconds(), Types.INTEGER)
                .addValue("maxSpeed", s.maxSpeedKmh(), Types.REAL).addValue("avgSpeed", s.avgSpeedKmh(), Types.REAL)
                .addValue("stops", s.stopCount(), Types.SMALLINT);
        int updated = jdbc.update("""
                UPDATE dbo.trips SET end_time = :end, end_lat = :endLat, end_lon = :endLon, distance_km = :distance,
                       driving_seconds = :driving, idle_seconds = :idle, max_speed_kmh = :maxSpeed,
                       avg_speed_kmh = :avgSpeed, stop_count = :stops, alarm_count = """ + ALARM_COUNT + """
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :deviceId AND start_time = :start AND end_time IS NULL
                """, p);
        if (updated > 0) {
            return updated;
        }
        return jdbc.update("""
                INSERT INTO dbo.trips (tenant_id, device_id, driver_id, start_time, end_time, start_lat, start_lon,
                                       end_lat, end_lon, distance_km, driving_seconds, idle_seconds, max_speed_kmh,
                                       avg_speed_kmh, stop_count, alarm_count)
                SELECT :tenantId, :deviceId,
                       (SELECT TOP (1) driver_id FROM dbo.device_driver_assignments
                        WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :deviceId AND assigned_from <= :start
                          AND (assigned_to IS NULL OR assigned_to > :start) ORDER BY assigned_from DESC),
                       :start, :end, :startLat, :startLon, :endLat, :endLon, :distance, :driving, :idle, :maxSpeed,
                       :avgSpeed, :stops, """ + ALARM_COUNT + """
                WHERE NOT EXISTS (SELECT 1 FROM dbo.trips WITH (UPDLOCK, HOLDLOCK)
                                  WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :deviceId
                                    AND start_time < COALESCE(:end, :now) AND COALESCE(end_time, :now) > :start)
                """, p);
    }

    private static final String ALARM_COUNT = """
            (SELECT CASE WHEN COUNT(*) > 32767 THEN 32767 ELSE COUNT(*) END FROM dbo.alarms
             WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :deviceId AND alarm_time >= :start
               AND alarm_time <= COALESCE(:end, :now)""" + AlertSql.SAFETY_ONLY_UNALIASED + """
            )
            """;

    /** Located points with a time, in time order (stop records with a time range have no single time). */
    static List<Point> points(List<TrackPointDto> track) {
        return track.stream()
                .filter(p -> p.deviceTime() != null && p.lat() != null && p.lon() != null)
                .map(p -> new Point(p.deviceTime(), p.lat(), p.lon(), p.speedKmh() == null ? 0f : p.speedKmh()))
                .sorted(Comparator.comparing(Point::time))
                .toList();
    }

    /** Splits time-ordered points into trips; the last one stays open when it moved within STOP_GAP of {@code until}. */
    static List<Segment> segments(List<Point> points, Instant until) {
        List<Segment> segments = new ArrayList<>();
        List<Point> current = new ArrayList<>();
        int lastMoving = -1;
        for (Point p : points) {
            if (!current.isEmpty()) {
                Point previous = current.get(current.size() - 1);
                Instant lastMove = current.get(lastMoving).time();
                boolean ended = !Duration.between(previous.time(), p.time()).minus(STOP_GAP).isNegative()
                        || !Duration.between(lastMove, p.time()).minus(STOP_GAP).isNegative();
                if (ended) {
                    add(segments, current.subList(0, lastMoving + 1), true);
                    current = new ArrayList<>();
                    lastMoving = -1;
                }
            }
            if (current.isEmpty() && !p.moving()) {
                continue;
            }
            current.add(p);
            if (p.moving()) {
                lastMoving = current.size() - 1;
            }
        }
        if (!current.isEmpty()) {
            boolean closed = !Duration.between(current.get(lastMoving).time(), until).minus(STOP_GAP).isNegative();
            add(segments, current.subList(0, lastMoving + 1), closed);
        }
        return segments;
    }

    private static void add(List<Segment> segments, List<Point> trip, boolean closed) {
        double km = 0;
        long driving = 0;
        long idle = 0;
        int stops = 0;
        float maxSpeed = 0;
        Instant stillSince = null;
        for (int i = 0; i < trip.size(); i++) {
            Point p = trip.get(i);
            maxSpeed = Math.max(maxSpeed, p.speedKmh());
            if (i > 0) {
                Point a = trip.get(i - 1);
                long seconds = Duration.between(a.time(), p.time()).getSeconds();
                double step = haversineKm(a, p);
                if (seconds > 0 && step / seconds * 3600 <= MAX_STEP_KMH) {
                    km += step;
                }
                if (a.moving() || p.moving()) {
                    driving += seconds;
                } else {
                    idle += seconds;
                }
            }
            if (!p.moving() && stillSince == null) {
                stillSince = trip.get(i - 1).time();
            } else if (p.moving() && stillSince != null) {
                if (!Duration.between(stillSince, p.time()).minus(MIN_STOP).isNegative()) {
                    stops++;
                }
                stillSince = null;
            }
        }
        if (km < MIN_TRIP_KM) {
            return;
        }
        Point first = trip.get(0);
        Point last = trip.get(trip.size() - 1);
        BigDecimal distance = BigDecimal.valueOf(km).setScale(3, RoundingMode.HALF_UP);
        Float avg = driving == 0 ? null : (float) (km / driving * 3600);
        segments.add(new Segment(first.time(), closed ? last.time() : null, first, last, distance, (int) driving,
                (int) idle, maxSpeed, avg, stops));
    }

    static double haversineKm(Point a, Point b) {
        double dLat = Math.toRadians(b.lat() - a.lat());
        double dLon = Math.toRadians(b.lon() - a.lon());
        double h = Math.pow(Math.sin(dLat / 2), 2)
                + Math.cos(Math.toRadians(a.lat())) * Math.cos(Math.toRadians(b.lat())) * Math.pow(Math.sin(dLon / 2), 2);
        return 2 * 6371.0088 * Math.asin(Math.min(1, Math.sqrt(h)));
    }

    private static Instant max(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }
}
