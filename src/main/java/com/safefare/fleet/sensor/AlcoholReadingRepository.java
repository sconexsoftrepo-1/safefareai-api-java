package com.safefare.fleet.sensor;

import com.safefare.fleet.common.persistence.Times;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Optional;

/** Alcohol Sensor readings in dbo.sensor. Read-only; every statement is parameterized. */
@Repository
public class AlcoholReadingRepository {

    /** dbo.sensor_types.sensor_sub_id of the Alcohol Sensor. */
    public static final int ALCOHOL_SENSOR = 5;

    /** A stored reading with its sensor type name, unchanged. */
    public record AlcoholReading(String sensorId, String sensorName, String sensorData, Instant timestamp) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    public AlcoholReadingRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * The latest active alcohol reading of the bus in [from, to); a null bound is open. Ties on the timestamp are
     * broken by sensor_id so the answer is stable. Uses ix_sensor_device_type_time.
     */
    public Optional<AlcoholReading> latest(long tenantId, long deviceId, Instant from, Instant to) {
        return jdbc.query("""
                SELECT TOP (1) s.sensor_id, st.sensor_name, s.sensor_data, s.[timestamp]
                FROM dbo.sensor s JOIN dbo.sensor_types st ON st.sensor_sub_id = s.sensor_sub_id
                WHERE s.device_id = :deviceId AND s.tenant_id = :tenantId AND s.sensor_sub_id = :subId
                  AND s.active_status = 1
                  AND (:from IS NULL OR s.[timestamp] >= :from) AND (:to IS NULL OR s.[timestamp] < :to)
                ORDER BY s.[timestamp] DESC, s.sensor_id""",
                new MapSqlParameterSource("deviceId", deviceId).addValue("tenantId", tenantId)
                        .addValue("subId", ALCOHOL_SENSOR)
                        .addValue("from", Times.utc(from), Types.TIMESTAMP)
                        .addValue("to", Times.utc(to), Types.TIMESTAMP),
                (rs, i) -> new AlcoholReading(rs.getString("sensor_id"), rs.getString("sensor_name"),
                        rs.getString("sensor_data"),
                        Times.fromJdbc(rs.getObject("timestamp", LocalDateTime.class)))).stream().findFirst();
    }
}
