package com.safefare.fleet.sensor;

import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.sensor.StopGeometry.LatLon;
import com.safefare.fleet.sensor.StopVisitDetector.Position;
import com.safefare.fleet.sensor.StopVisitDetector.Stop;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * dbo.stops (stop-visit history) plus the existing data stop detection reads: stops are geofences bound to the bus
 * or its group (dbo.geofences / geofence_points / geofence_bindings), GPS is dbo.device_positions.
 */
@Repository
public class StopVisitRepository {

    /** A device that has at least one stop bound to it. */
    public record DeviceKey(long tenantId, long deviceId) {
    }

    /** An existing visit row that the current visit continues. */
    record Existing(long stopId, Instant stopVisitTime, Integer countOfPeople) {
    }

    private static final int MAX_POSITIONS = 20_000;

    private static final String BOUND_STOP = """
            g.tenant_id = d.tenant_id AND g.deleted_at IS NULL AND g.enabled = 1 AND g.shape_type IN ('POINT', 'AREA')
            AND EXISTS (SELECT 1 FROM dbo.geofence_bindings b WHERE b.geofence_id = g.id
                        AND ((b.target_type = 'DEVICE' AND b.target_id = d.id)
                          OR (b.target_type = 'GROUP' AND b.target_id = d.group_id)))""";

    private final NamedParameterJdbcTemplate jdbc;

    public StopVisitRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Serializes stop-visit processing per bus for the rest of the transaction (no extra table: SQL Server
     * application lock). Concurrent readings of the same bus wait; different buses never block each other.
     */
    public void lockDevice(long deviceId) {
        Integer result = jdbc.queryForObject("""
                SET NOCOUNT ON;
                DECLARE @r int;
                EXEC @r = sp_getapplock @Resource = :resource, @LockMode = 'Exclusive', @LockOwner = 'Transaction',
                                        @LockTimeout = 30000;
                SELECT @r;""", Map.of("resource", "fleet:stops:device:" + deviceId), Integer.class);
        if (result == null || result < 0) {
            throw new IllegalStateException("Could not lock stop processing for device " + deviceId + " (" + result + ")");
        }
    }

    /** Geofences usable as stops for the bus, with their points. */
    public List<RawStop> boundStops(long deviceId) {
        Map<Long, RawStop> out = new LinkedHashMap<>();
        jdbc.query("SELECT g.id, g.name, g.shape_type, p.lat, p.lon FROM dbo.devices d"
                + " JOIN dbo.geofences g ON " + BOUND_STOP
                + " JOIN dbo.geofence_points p ON p.geofence_id = g.id"
                + " WHERE d.id = :deviceId AND d.deleted_at IS NULL ORDER BY g.id, p.seq",
                Map.of("deviceId", deviceId), rs -> {
            RawStop s = out.computeIfAbsent(rs.getLong("id"), id -> {
                try {
                    return new RawStop(id, rs.getString("name"), rs.getString("shape_type"), new ArrayList<>());
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            s.points().add(new LatLon(rs.getDouble("lat"), rs.getDouble("lon")));
        });
        return new ArrayList<>(out.values());
    }

    /** A stop geofence as stored. */
    public record RawStop(long geofenceId, String name, String shapeType, List<LatLon> points) {
    }

    /** Buses with a bound stop and GPS since {@code since}, in active tenants (background processing). */
    public List<DeviceKey> devicesToProcess(Instant since) {
        return jdbc.query("SELECT d.tenant_id, d.id FROM dbo.devices d"
                        + " JOIN dbo.tenants t ON t.id = d.tenant_id AND t.status = 'ACTIVE'"
                        + " WHERE d.deleted_at IS NULL"
                        + " AND EXISTS (SELECT 1 FROM dbo.geofences g WHERE " + BOUND_STOP + ")"
                        + " AND EXISTS (SELECT 1 FROM dbo.device_positions p"
                        + " WHERE p.device_id = d.id AND p.device_time >= :since)",
                new MapSqlParameterSource().addValue("since", Times.utc(since), Types.TIMESTAMP),
                (rs, i) -> new DeviceKey(rs.getLong(1), rs.getLong(2)));
    }

    /** Stored GPS positions of the bus in [from, to], oldest first. */
    public List<Position> positions(long deviceId, Instant from, Instant to) {
        return jdbc.query("""
                SELECT TOP (:max) device_time, lat, lon, speed_kmh
                FROM dbo.device_positions
                WHERE device_id = :deviceId AND device_time >= :from AND device_time <= :to
                ORDER BY device_time""",
                new MapSqlParameterSource("max", MAX_POSITIONS).addValue("deviceId", deviceId)
                        .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP),
                (rs, i) -> new Position(instant(rs, "device_time"), rs.getDouble("lat"), rs.getDouble("lon"),
                        (Float) rs.getObject("speed_kmh", Float.class)));
    }

    /**
     * The visit row the detected visit continues: same bus and stop, started after {@code lowerExclusive} and not
     * after {@code lastInside}. Locked until the transaction ends.
     */
    Optional<Existing> findContinuing(long deviceId, Stop stop, Instant lowerExclusive, Instant lastInside) {
        return jdbc.query("""
                SELECT TOP (1) stop_id, stop_visit_time, count_of_people
                FROM dbo.stops WITH (UPDLOCK, HOLDLOCK)
                WHERE device_id = :deviceId AND stop_name = :name AND lat = :lat AND lon = :lon
                  AND stop_visit_time > :lower AND stop_visit_time <= :lastInside
                ORDER BY stop_visit_time DESC""",
                stopParams(deviceId, stop).addValue("lower", Times.utc(lowerExclusive), Types.TIMESTAMP)
                        .addValue("lastInside", Times.utc(lastInside), Types.TIMESTAMP),
                (rs, i) -> new Existing(rs.getLong("stop_id"), instant(rs, "stop_visit_time"),
                        (Integer) rs.getObject("count_of_people"))).stream().findFirst();
    }

    long insert(long deviceId, Stop stop, Integer count, Instant visitTime) {
        Long id = jdbc.queryForObject("""
                INSERT INTO dbo.stops (device_id, stop_name, lat, lon, count_of_people, stop_visit_time)
                OUTPUT inserted.stop_id
                VALUES (:deviceId, :name, :lat, :lon, :count, :time)""",
                stopParams(deviceId, stop).addValue("count", count, Types.INTEGER)
                        .addValue("time", Times.utc(visitTime), Types.TIMESTAMP), Long.class);
        return id == null ? 0 : id;
    }

    void update(long stopId, Integer count, Instant visitTime) {
        jdbc.update("UPDATE dbo.stops SET count_of_people = :count, stop_visit_time = :time WHERE stop_id = :id",
                new MapSqlParameterSource("id", stopId).addValue("count", count, Types.INTEGER)
                        .addValue("time", Times.utc(visitTime), Types.TIMESTAMP));
    }

    private static MapSqlParameterSource stopParams(long deviceId, Stop stop) {
        return new MapSqlParameterSource("deviceId", deviceId).addValue("name", stop.name())
                .addValue("lat", stop.lat6(), Types.DECIMAL).addValue("lon", stop.lon6(), Types.DECIMAL);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return Times.fromJdbc(rs.getObject(column, LocalDateTime.class));
    }
}
