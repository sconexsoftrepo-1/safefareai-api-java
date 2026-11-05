package com.safefare.fleet.monitor;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;

/**
 * JDBC access to the high-volume telemetry tables. Timestamps are bound and read as UTC
 * {@link LocalDateTime}, matching Hibernate's {@code jdbc.time_zone=UTC} handling of datetime2.
 */
@Repository
public class TelemetryRepository {

    public record LatestRow(long deviceId, long tenantId, Instant deviceTime, Double lat, Double lon, Float speedKmh,
                            Short directionDeg, Float altitudeM, BigDecimal mileageKm, short statusCode,
                            Short positionMode, Short batteryPct, Short gsmSignal, Short networkType, String sensors,
                            String activeAlarm, boolean videoCapable) {
    }

    public record PositionRow(long tenantId, long deviceId, Instant deviceTime, double lat, double lon, Float speedKmh,
                              Short directionDeg, Float altitudeM, BigDecimal mileageKm, Short runState,
                              Short positionState, Short batteryPct, boolean backfill, String extra) {
    }

    /** Latest state joined with the device identity. */
    public record LatestView(long deviceId, Long vendorVehicleId, String name, String terminalNo, LatestRow state,
                             Instant receivedAt) {
    }

    private static final String MERGE_LATEST = """
            MERGE dbo.device_latest_state WITH (HOLDLOCK) AS t
            USING (SELECT :deviceId AS device_id) AS s ON t.device_id = s.device_id
            WHEN MATCHED THEN UPDATE SET
                device_time = COALESCE(:deviceTime, t.device_time),
                received_at = SYSUTCDATETIME(),
                lat = COALESCE(:lat, t.lat), lon = COALESCE(:lon, t.lon),
                speed_kmh = :speed, direction_deg = :direction, altitude_m = :altitude,
                mileage_km = COALESCE(:mileage, t.mileage_km), status_code = :status,
                position_mode = :positionMode, battery_pct = :battery, gsm_signal = :gsm,
                network_type = :network, sensors = :sensors, active_alarm = :alarm,
                video_capable = :video, updated_at = SYSUTCDATETIME()
            WHEN NOT MATCHED THEN INSERT
                (device_id, tenant_id, device_time, lat, lon, speed_kmh, direction_deg, altitude_m, mileage_km,
                 status_code, position_mode, battery_pct, gsm_signal, network_type, sensors, active_alarm, video_capable)
            VALUES (:deviceId, :tenantId, :deviceTime, :lat, :lon, :speed, :direction, :altitude, :mileage,
                    :status, :positionMode, :battery, :gsm, :network, :sensors, :alarm, :video);
            """;

    private static final String INSERT_POSITION = """
            INSERT INTO dbo.device_positions
                (tenant_id, device_id, device_time, lat, lon, speed_kmh, direction_deg, altitude_m, mileage_km,
                 run_state, position_state, battery_pct, is_backfill, extra)
            SELECT :tenantId, :deviceId, :deviceTime, :lat, :lon, :speed, :direction, :altitude, :mileage,
                   :runState, :positionState, :battery, :backfill, :extra
            WHERE NOT EXISTS (SELECT 1 FROM dbo.device_positions WITH (UPDLOCK, HOLDLOCK)
                              WHERE device_id = :deviceId AND device_time = :deviceTime)
            """;

    private static final String SELECT_LATEST = """
            SELECT d.id, d.vendor_vehicle_id, d.name, d.terminal_no, s.tenant_id, s.device_time, s.received_at,
                   s.lat, s.lon, s.speed_kmh, s.direction_deg, s.altitude_m, s.mileage_km, s.status_code,
                   s.position_mode, s.battery_pct, s.gsm_signal, s.network_type, s.sensors, s.active_alarm,
                   s.video_capable
            FROM dbo.devices d
            JOIN dbo.device_latest_state s ON s.device_id = d.id AND s.tenant_id = d.tenant_id
            WHERE (:tenantId = 0 OR d.tenant_id = :tenantId) AND d.deleted_at IS NULL AND d.id IN (:ids)
            ORDER BY d.name, d.id
            """;

    private static final String SELECT_POSITIONS = """
            SELECT TOP (:limit) tenant_id, device_id, device_time, lat, lon, speed_kmh, direction_deg, altitude_m,
                   mileage_km, run_state, position_state, battery_pct, is_backfill, extra
            FROM dbo.device_positions
            WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND device_id = :deviceId AND device_time BETWEEN :from AND :to
            ORDER BY device_time
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public TelemetryRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void upsertLatest(LatestRow r) {
        jdbc.update(MERGE_LATEST, new MapSqlParameterSource()
                .addValue("deviceId", r.deviceId(), Types.BIGINT).addValue("tenantId", r.tenantId(), Types.BIGINT)
                .addValue("deviceTime", utc(r.deviceTime()), Types.TIMESTAMP)
                .addValue("lat", r.lat(), Types.DOUBLE).addValue("lon", r.lon(), Types.DOUBLE)
                .addValue("speed", r.speedKmh(), Types.REAL).addValue("direction", r.directionDeg(), Types.SMALLINT)
                .addValue("altitude", r.altitudeM(), Types.REAL).addValue("mileage", r.mileageKm(), Types.DECIMAL)
                .addValue("status", r.statusCode(), Types.SMALLINT)
                .addValue("positionMode", r.positionMode(), Types.SMALLINT)
                .addValue("battery", r.batteryPct(), Types.SMALLINT).addValue("gsm", r.gsmSignal(), Types.SMALLINT)
                .addValue("network", r.networkType(), Types.SMALLINT).addValue("sensors", r.sensors(), Types.NVARCHAR)
                .addValue("alarm", r.activeAlarm(), Types.VARCHAR).addValue("video", r.videoCapable(), Types.BIT));
    }

    /** Inserts positions that are not stored yet; returns the number inserted. */
    public int insertPositions(List<PositionRow> rows) {
        if (rows.isEmpty()) {
            return 0;
        }
        SqlParameterSource[] batch = rows.stream().map(p -> new MapSqlParameterSource()
                .addValue("tenantId", p.tenantId(), Types.BIGINT).addValue("deviceId", p.deviceId(), Types.BIGINT)
                .addValue("deviceTime", utc(p.deviceTime()), Types.TIMESTAMP)
                .addValue("lat", p.lat(), Types.DOUBLE).addValue("lon", p.lon(), Types.DOUBLE)
                .addValue("speed", p.speedKmh(), Types.REAL).addValue("direction", p.directionDeg(), Types.SMALLINT)
                .addValue("altitude", p.altitudeM(), Types.REAL).addValue("mileage", p.mileageKm(), Types.DECIMAL)
                .addValue("runState", p.runState(), Types.SMALLINT)
                .addValue("positionState", p.positionState(), Types.SMALLINT)
                .addValue("battery", p.batteryPct(), Types.SMALLINT).addValue("backfill", p.backfill(), Types.BIT)
                .addValue("extra", p.extra(), Types.NVARCHAR)).toArray(SqlParameterSource[]::new);
        int inserted = 0;
        for (int n : jdbc.batchUpdate(INSERT_POSITION, batch)) {
            inserted += Math.max(n, 0);
        }
        return inserted;
    }

    public List<LatestView> latest(long tenantId, Collection<Long> deviceIds) {
        if (deviceIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query(SELECT_LATEST, new MapSqlParameterSource("tenantId", tenantId).addValue("ids", deviceIds),
                (rs, i) -> new LatestView(rs.getLong("id"), (Long) rs.getObject("vendor_vehicle_id"), rs.getString("name"),
                        rs.getString("terminal_no"),
                        new LatestRow(rs.getLong("id"), rs.getLong("tenant_id"), instant(rs, "device_time"),
                                (Double) rs.getObject("lat"), (Double) rs.getObject("lon"), floatOrNull(rs, "speed_kmh"),
                                shortOrNull(rs, "direction_deg"), floatOrNull(rs, "altitude_m"), rs.getBigDecimal("mileage_km"),
                                rs.getShort("status_code"), shortOrNull(rs, "position_mode"), shortOrNull(rs, "battery_pct"),
                                shortOrNull(rs, "gsm_signal"), shortOrNull(rs, "network_type"), rs.getString("sensors"),
                                rs.getString("active_alarm"), rs.getBoolean("video_capable")),
                        instant(rs, "received_at")));
    }

    public List<PositionRow> positions(long tenantId, long deviceId, Instant from, Instant to, int limit) {
        return jdbc.query(SELECT_POSITIONS, new MapSqlParameterSource("tenantId", tenantId)
                        .addValue("deviceId", deviceId).addValue("from", utc(from), Types.TIMESTAMP)
                        .addValue("to", utc(to), Types.TIMESTAMP).addValue("limit", limit),
                (rs, i) -> new PositionRow(rs.getLong("tenant_id"), rs.getLong("device_id"), instant(rs, "device_time"),
                        rs.getDouble("lat"), rs.getDouble("lon"), floatOrNull(rs, "speed_kmh"),
                        shortOrNull(rs, "direction_deg"), floatOrNull(rs, "altitude_m"), rs.getBigDecimal("mileage_km"),
                        shortOrNull(rs, "run_state"), shortOrNull(rs, "position_state"), shortOrNull(rs, "battery_pct"),
                        rs.getBoolean("is_backfill"), rs.getString("extra")));
    }

    static LocalDateTime utc(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        LocalDateTime value = rs.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private static Short shortOrNull(ResultSet rs, String column) throws SQLException {
        short v = rs.getShort(column);
        return rs.wasNull() ? null : v;
    }

    private static Float floatOrNull(ResultSet rs, String column) throws SQLException {
        float v = rs.getFloat(column);
        return rs.wasNull() ? null : v;
    }
}
