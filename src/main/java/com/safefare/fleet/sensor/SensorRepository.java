package com.safefare.fleet.sensor;

import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.sensor.SensorDtos.LatestOnboardDto;
import com.safefare.fleet.sensor.SensorDtos.SensorReadingDto;
import com.safefare.fleet.sensor.SensorDtos.SensorTypeDto;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** dbo.sensor_types and dbo.sensor (raw readings). Every statement is parameterized. */
@Repository
public class SensorRepository {

    /**
     * IR passenger sensor. sensor_data is either a whole number (people on board) or a door-counter JSON object
     * {"in": boarded, "out": alighted, "count": on board after the event}.
     */
    public static final int IR_SENSOR = 3;

    /** Onboard count of an IR reading (alias r): a plain whole number, or "count" of a JSON reading; else NULL. */
    static final String IR_COUNT = "COALESCE(TRY_CONVERT(int, r.sensor_data), CASE WHEN ISJSON(r.sensor_data) = 1"
            + " THEN TRY_CONVERT(int, JSON_VALUE(r.sensor_data, '$.count')) END)";
    /** Boarded / alighted of an IR door-counter reading (alias r); NULL for plain-number readings. */
    static final String IR_IN = "CASE WHEN ISJSON(r.sensor_data) = 1 THEN TRY_CONVERT(int, JSON_VALUE(r.sensor_data, '$.in')) END";
    static final String IR_OUT = "CASE WHEN ISJSON(r.sensor_data) = 1 THEN TRY_CONVERT(int, JSON_VALUE(r.sensor_data, '$.out')) END";

    /** The bus a reading belongs to, with its tenant (for tenant_name). */
    public record DeviceRef(long id, long tenantId, String tenantName, String name, String terminalNo) {
    }

    /** A stored reading (for duplicate detection). */
    public record Stored(int sensorSubId, String sensorData, boolean activeStatus) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    public SensorRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<SensorTypeDto> types() {
        return jdbc.query("SELECT sensor_sub_id, sensor_name, description FROM dbo.sensor_types ORDER BY sensor_sub_id",
                Map.of(), (rs, i) -> new SensorTypeDto(rs.getInt(1), rs.getString(2), rs.getString(3)));
    }

    /** Live devices of the tenant among {@code ids} ({@code tenantId} 0 = any tenant), keyed by id. */
    public Map<Long, DeviceRef> devices(long tenantId, Collection<Long> ids) {
        Map<Long, DeviceRef> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        jdbc.query("""
                SELECT d.id, d.tenant_id, t.name AS tenant_name, d.name, d.terminal_no
                FROM dbo.devices d JOIN dbo.tenants t ON t.id = d.tenant_id
                WHERE d.id IN (:ids) AND d.deleted_at IS NULL AND (:tenantId = 0 OR d.tenant_id = :tenantId)""",
                new MapSqlParameterSource("ids", ids).addValue("tenantId", tenantId), rs -> {
                    out.put(rs.getLong("id"), new DeviceRef(rs.getLong("id"), rs.getLong("tenant_id"),
                            rs.getString("tenant_name"), rs.getString("name"), rs.getString("terminal_no")));
                });
        return out;
    }

    public Optional<DeviceRef> device(long tenantId, long id) {
        return Optional.ofNullable(devices(tenantId, List.of(id)).get(id));
    }

    /**
     * Inserts the reading unless one with the same key (device, sensor, timestamp) exists. UPDLOCK + HOLDLOCK
     * serializes concurrent inserts of the same key, so a retried message never creates a second row.
     *
     * @return true when inserted, false when the key already existed
     */
    public boolean insertIfAbsent(DeviceRef device, String sensorId, int sensorSubId, Instant timestamp, String data,
                                  boolean active) {
        return jdbc.update("""
                INSERT INTO dbo.sensor (sensor_id, sensor_sub_id, tenant_id, tenant_name, device_id, [timestamp],
                                        sensor_data, active_status)
                SELECT :sensorId, :subId, :tenantId, :tenantName, :deviceId, :ts, :data, :active
                WHERE NOT EXISTS (SELECT 1 FROM dbo.sensor WITH (UPDLOCK, HOLDLOCK)
                                  WHERE device_id = :deviceId AND sensor_id = :sensorId AND [timestamp] = :ts)""",
                new MapSqlParameterSource("sensorId", sensorId).addValue("subId", sensorSubId)
                        .addValue("tenantId", device.tenantId()).addValue("tenantName", Rows.truncate(device.tenantName(), 200))
                        .addValue("deviceId", device.id()).addValue("ts", Times.utc(timestamp), Types.TIMESTAMP)
                        .addValue("data", data).addValue("active", active)) == 1;
    }

    /** A reading of one sensor at a point in time. */
    public record Reading(int sensorSubId, String sensorData, Instant timestamp) {
    }

    /** The sensor's latest active reading strictly before {@code before}. */
    public Optional<Reading> previous(long deviceId, String sensorId, Instant before) {
        return jdbc.query("""
                SELECT TOP (1) sensor_sub_id, sensor_data, [timestamp] FROM dbo.sensor
                WHERE device_id = :deviceId AND sensor_id = :sensorId AND active_status = 1 AND [timestamp] < :before
                ORDER BY [timestamp] DESC""",
                new MapSqlParameterSource("deviceId", deviceId).addValue("sensorId", sensorId)
                        .addValue("before", Times.utc(before), Types.TIMESTAMP),
                (rs, i) -> new Reading(rs.getInt(1), rs.getString(2),
                        Times.fromJdbc(rs.getObject(3, java.time.LocalDateTime.class)))).stream().findFirst();
    }

    /** True when the sensor already has an active reading later than {@code after} (the new data is late). */
    public boolean hasLaterReading(long deviceId, String sensorId, Instant after) {
        Integer n = jdbc.queryForObject("""
                SELECT CASE WHEN EXISTS (SELECT 1 FROM dbo.sensor WHERE device_id = :deviceId AND sensor_id = :sensorId
                                         AND active_status = 1 AND [timestamp] > :after) THEN 1 ELSE 0 END""",
                new MapSqlParameterSource("deviceId", deviceId).addValue("sensorId", sensorId)
                        .addValue("after", Times.utc(after), Types.TIMESTAMP), Integer.class);
        return n != null && n == 1;
    }

    public Optional<Stored> find(long deviceId, String sensorId, Instant timestamp) {
        return jdbc.query("""
                SELECT sensor_sub_id, sensor_data, active_status FROM dbo.sensor
                WHERE device_id = :deviceId AND sensor_id = :sensorId AND [timestamp] = :ts""",
                new MapSqlParameterSource("deviceId", deviceId).addValue("sensorId", sensorId)
                        .addValue("ts", Times.utc(timestamp), Types.TIMESTAMP),
                (rs, i) -> new Stored(rs.getInt(1), rs.getString(2), rs.getBoolean(3))).stream().findFirst();
    }

    /**
     * The onboard count during [from, to): the latest active IR reading that is a valid non-negative whole number.
     * Readings are ordered by their own timestamp, so the arrival order of messages does not matter.
     */
    public Optional<LatestOnboardDto> latestOnboard(long deviceId, Instant from, Instant to) {
        return jdbc.query("SELECT TOP (1) x.cnt, r.[timestamp], r.sensor_id FROM dbo.sensor r"
                        + " CROSS APPLY (SELECT " + IR_COUNT + " AS cnt) x"
                        + " WHERE r.device_id = :deviceId AND r.sensor_sub_id = :ir AND r.active_status = 1"
                        + " AND (:from IS NULL OR r.[timestamp] >= :from) AND (:to IS NULL OR r.[timestamp] < :to)"
                        + " AND x.cnt >= 0 ORDER BY r.[timestamp] DESC, r.sensor_id",
                new MapSqlParameterSource("deviceId", deviceId).addValue("ir", IR_SENSOR)
                        .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP),
                (rs, i) -> new LatestOnboardDto(rs.getInt("cnt"), Times.fromJdbc(rs.getObject("timestamp", java.time.LocalDateTime.class)),
                        rs.getString("sensor_id"))).stream().findFirst();
    }

    public long countReadings(long deviceId, Integer sensorSubId, Instant from, Instant to) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.sensor s" + READINGS_WHERE,
                readingParams(deviceId, sensorSubId, from, to), Long.class);
        return n == null ? 0 : n;
    }

    /** Readings of one bus, newest first. */
    public List<SensorReadingDto> readings(long deviceId, Integer sensorSubId, Instant from, Instant to, int offset, int size) {
        return jdbc.query("""
                SELECT s.sensor_id, s.sensor_sub_id, st.sensor_name, s.tenant_id, s.tenant_name, s.device_id, s.[timestamp],
                       s.sensor_data,
                       CASE WHEN s.sensor_sub_id = 3
                            THEN COALESCE(TRY_CONVERT(int, s.sensor_data), CASE WHEN ISJSON(s.sensor_data) = 1
                                 THEN TRY_CONVERT(int, JSON_VALUE(s.sensor_data, '$.count')) END)
                            ELSE TRY_CONVERT(int, s.sensor_data) END AS numeric_value, s.active_status
                FROM dbo.sensor s JOIN dbo.sensor_types st ON st.sensor_sub_id = s.sensor_sub_id"""
                        + READINGS_WHERE
                        + " ORDER BY s.[timestamp] DESC, s.sensor_id OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY",
                readingParams(deviceId, sensorSubId, from, to).addValue("offset", offset).addValue("size", size),
                (rs, i) -> new SensorReadingDto(rs.getString("sensor_id"), rs.getInt("sensor_sub_id"),
                        rs.getString("sensor_name"), rs.getLong("tenant_id"), rs.getString("tenant_name"),
                        rs.getLong("device_id"), Times.fromJdbc(rs.getObject("timestamp", java.time.LocalDateTime.class)),
                        rs.getString("sensor_data"), (Integer) rs.getObject("numeric_value"), rs.getBoolean("active_status")));
    }

    /** Starts with a space: it is appended to "FROM dbo.sensor s ...". */
    private static final String READINGS_WHERE = " WHERE s.device_id = :deviceId"
            + " AND (:subId IS NULL OR s.sensor_sub_id = :subId) AND s.[timestamp] >= :from AND s.[timestamp] < :to";

    private static MapSqlParameterSource readingParams(long deviceId, Integer sensorSubId, Instant from, Instant to) {
        return new MapSqlParameterSource("deviceId", deviceId).addValue("subId", sensorSubId, Types.INTEGER)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP);
    }
}
