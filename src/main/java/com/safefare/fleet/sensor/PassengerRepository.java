package com.safefare.fleet.sensor;

import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.sensor.PassengerLedger.Bms;
import com.safefare.fleet.sensor.PassengerLedger.Ir;
import com.safefare.fleet.sensor.PassengerLedger.Visit;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Reads what the passenger calculation needs (dbo.stops, dbo.BMS, dbo.sensor, the bus's vehicle capacity) and records
 * passenger alerts (dbo.passenger_alerts). Source tables are only read.
 */
@Repository
public class PassengerRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public PassengerRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** passenger_capacity of the (non-deleted) vehicle the device is fitted in; empty when none is set. */
    public Optional<Integer> vehicleCapacity(long deviceId) {
        return jdbc.query("""
                SELECT v.passenger_capacity FROM dbo.devices d
                JOIN dbo.vehicles v ON v.tenant_id = d.tenant_id AND v.id = d.vehicle_id AND v.deleted_at IS NULL
                WHERE d.id = :deviceId AND v.passenger_capacity IS NOT NULL""",
                Map.of("deviceId", deviceId), (rs, i) -> rs.getInt(1)).stream().findFirst();
    }

    public long countVisits(long deviceId, Instant from, Instant to) {
        Long n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM dbo.stops
                WHERE device_id = :deviceId AND stop_visit_time >= :from AND stop_visit_time < :to""",
                new MapSqlParameterSource("deviceId", deviceId).addValue("from", Times.utc(from), Types.TIMESTAMP)
                        .addValue("to", Times.utc(to), Types.TIMESTAMP), Long.class);
        return n == null ? 0 : n;
    }

    /**
     * Stop visits of the bus in [from, to), oldest first, each with
     * <ul>
     *   <li>the latest dbo.BMS row of the same bus and tenant linked to it (stop_id) and how many there are;</li>
     *   <li>its IR window: the active IR readings from the visit until the bus's next visit (any later visit, also
     *       beyond {@code to}; {@code tailSeconds} after the last one): count, how many carry both "in" and "out",
     *       their sums and the latest reading time.</li>
     * </ul>
     */
    public List<Visit> visits(long tenantId, long deviceId, Instant from, Instant to, int tailSeconds, int limit) {
        String sql = """
                WITH v AS (
                    SELECT s.stop_id, s.device_id, s.stop_name, s.lat, s.lon, s.count_of_people, s.stop_visit_time,
                           COALESCE(LEAD(s.stop_visit_time) OVER (ORDER BY s.stop_visit_time, s.stop_id),
                                    DATEADD(second, :tail, s.stop_visit_time)) AS window_end
                    FROM dbo.stops s
                    WHERE s.device_id = :deviceId AND s.stop_visit_time >= :from
                )
                SELECT TOP (:limit) v.stop_id, v.stop_name, v.lat, v.lon, v.stop_visit_time, v.count_of_people,
                       ir.readings, ir.with_in_out, ir.boarded, ir.alighted, ir.last_reading,
                       b.bms_id, b.stop_sequence, b.passengers_boarded, b.passengers_alighted, b.passenger_count,
                       b.stop_visit_time AS bms_time, bc.n AS bms_rows
                FROM v
                OUTER APPLY (
                    SELECT COUNT(*) AS readings,
                           SUM(CASE WHEN x.i IS NOT NULL AND x.o IS NOT NULL THEN 1 ELSE 0 END) AS with_in_out,
                           SUM(x.i) AS boarded, SUM(x.o) AS alighted, MAX(r.[timestamp]) AS last_reading
                    FROM dbo.sensor r
                    CROSS APPLY (SELECT %s AS i, %s AS o) x
                    WHERE r.device_id = v.device_id AND r.sensor_sub_id = 3 AND r.active_status = 1
                      AND r.[timestamp] >= v.stop_visit_time AND r.[timestamp] < v.window_end
                ) ir
                OUTER APPLY (
                    SELECT TOP (1) bms_id, stop_sequence, passengers_boarded, passengers_alighted, passenger_count,
                           stop_visit_time
                    FROM dbo.BMS
                    WHERE stop_id = v.stop_id AND device_id = v.device_id AND (:tenantId = 0 OR tenant_id = :tenantId)
                    ORDER BY stop_visit_time DESC, bms_id DESC
                ) b
                OUTER APPLY (
                    SELECT COUNT(*) AS n FROM dbo.BMS
                    WHERE stop_id = v.stop_id AND device_id = v.device_id AND (:tenantId = 0 OR tenant_id = :tenantId)
                ) bc
                WHERE v.stop_visit_time < :to
                ORDER BY v.stop_visit_time, v.stop_id""".formatted(SensorRepository.IR_IN, SensorRepository.IR_OUT);
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", deviceId)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP)
                .addValue("tail", tailSeconds).addValue("limit", limit);
        return jdbc.query(sql, p, (rs, i) -> {
            Long bmsId = (Long) rs.getObject("bms_id");
            Bms bms = bmsId == null ? null : new Bms(bmsId, rs.getInt("stop_sequence"), rs.getInt("passengers_boarded"),
                    rs.getInt("passengers_alighted"), rs.getInt("passenger_count"), instant(rs, "bms_time"),
                    rs.getInt("bms_rows"));
            Ir ir = new Ir(rs.getInt("readings"), rs.getInt("with_in_out"), (Integer) rs.getObject("boarded"),
                    (Integer) rs.getObject("alighted"), instant(rs, "last_reading"));
            return new Visit(rs.getLong("stop_id"), rs.getString("stop_name"), rs.getBigDecimal("lat"),
                    rs.getBigDecimal("lon"), instant(rs, "stop_visit_time"), (Integer) rs.getObject("count_of_people"),
                    bms, ir);
        });
    }

    /** One flagged stop visit to record. */
    public record Alert(long tenantId, long deviceId, long stopId, String alertType, String stopName,
                        Instant stopVisitTime, int busCapacity, Integer actualCount, Integer sensorCount,
                        Integer difference, Integer overCapacityBy) {
    }

    /** Records the alert unless the stop visit already has one of that type. @return true when recorded now */
    public boolean insertAlert(Alert a) {
        try {
            return jdbc.update("""
                    INSERT INTO dbo.passenger_alerts (tenant_id, device_id, stop_id, alert_type, stop_name, stop_visit_time,
                                                      bus_capacity, actual_count, sensor_count, difference, over_capacity_by)
                    SELECT :tenantId, :deviceId, :stopId, :type, :stopName, :time, :capacity, :actual, :sensor, :diff, :over
                    WHERE NOT EXISTS (SELECT 1 FROM dbo.passenger_alerts WITH (UPDLOCK, HOLDLOCK)
                                      WHERE stop_id = :stopId AND alert_type = :type)""",
                    new MapSqlParameterSource("tenantId", a.tenantId()).addValue("deviceId", a.deviceId())
                            .addValue("stopId", a.stopId()).addValue("type", a.alertType())
                            .addValue("stopName", a.stopName()).addValue("time", Times.utc(a.stopVisitTime()), Types.TIMESTAMP)
                            .addValue("capacity", a.busCapacity()).addValue("actual", a.actualCount(), Types.INTEGER)
                            .addValue("sensor", a.sensorCount(), Types.INTEGER).addValue("diff", a.difference(), Types.INTEGER)
                            .addValue("over", a.overCapacityBy(), Types.INTEGER)) == 1;
        } catch (DuplicateKeyException e) {
            return false; // recorded concurrently
        }
    }

    /**
     * Raises the alert on the Alerts screen: a platform alarm (dbo.alarms, source 2) of type {@code alarmTypeId} at the
     * stop visit, keyed by {@code vendorAlarmId} so it is created once. No media is expected (media_status NONE).
     *
     * @return the alarm id (existing or created now)
     */
    public long upsertPlatformAlarm(long tenantId, long deviceId, int alarmTypeId, String vendorAlarmId, Instant alarmTime,
                                    int severity, java.math.BigDecimal lat, java.math.BigDecimal lon, String address,
                                    String rawPayload) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", deviceId)
                .addValue("typeId", alarmTypeId).addValue("vendorId", vendorAlarmId)
                .addValue("time", Times.utc(alarmTime), Types.TIMESTAMP).addValue("severity", severity)
                .addValue("lat", lat == null ? null : lat.doubleValue(), Types.DOUBLE)
                .addValue("lon", lon == null ? null : lon.doubleValue(), Types.DOUBLE)
                .addValue("address", com.safefare.fleet.common.persistence.Rows.truncate(address, 300), Types.VARCHAR)
                .addValue("raw", rawPayload, Types.NVARCHAR);
        jdbc.update("""
                INSERT INTO dbo.alarms (tenant_id, device_id, alarm_type_id, vendor_alarm_id, alarm_time, severity, source,
                                        lat, lon, address, media_status, raw_payload)
                SELECT :tenantId, :deviceId, :typeId, :vendorId, :time, :severity, 2, :lat, :lon, :address, 'NONE', :raw
                WHERE NOT EXISTS (SELECT 1 FROM dbo.alarms WITH (UPDLOCK, HOLDLOCK)
                                  WHERE tenant_id = :tenantId AND vendor_alarm_id = :vendorId AND alarm_time = :time)""", p);
        Long id = jdbc.queryForObject("""
                SELECT id FROM dbo.alarms WHERE tenant_id = :tenantId AND vendor_alarm_id = :vendorId AND alarm_time = :time""",
                p, Long.class);
        return id == null ? 0 : id;
    }

    public void markNotified(long stopId, String alertType) {
        jdbc.update("UPDATE dbo.passenger_alerts SET notified = 1 WHERE stop_id = :stopId AND alert_type = :type",
                Map.of("stopId", stopId, "type", alertType));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return Times.fromJdbc(rs.getObject(column, LocalDateTime.class));
    }
}
