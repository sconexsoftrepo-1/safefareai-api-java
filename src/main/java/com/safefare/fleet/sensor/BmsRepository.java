package com.safefare.fleet.sensor;

import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.sensor.BmsDtos.BmsRowDto;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

/**
 * dbo.BMS (actual counts), read only. The stop-wise join with dbo.stops and the IR readings used for the
 * reconciliation is in {@link PassengerRepository}.
 */
@Repository
public class BmsRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public BmsRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long countRows(long tenantId, long deviceId, Instant from, Instant to) {
        Long n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM dbo.BMS
                WHERE device_id = :deviceId AND (:tenantId = 0 OR tenant_id = :tenantId)
                  AND stop_visit_time >= :from AND stop_visit_time < :to""",
                params(tenantId, deviceId, from, to), Long.class);
        return n == null ? 0 : n;
    }

    /** BMS rows of the bus in [from, to), in visit order. */
    public List<BmsRowDto> rows(long tenantId, long deviceId, Instant from, Instant to, int limit) {
        return jdbc.query("""
                SELECT TOP (:limit) bms_id, tenant_id, device_id, stop_id, stop_sequence, stop_name, lat, lon,
                       stop_visit_time, passengers_boarded, passengers_alighted, passenger_count
                FROM dbo.BMS
                WHERE device_id = :deviceId AND (:tenantId = 0 OR tenant_id = :tenantId)
                  AND stop_visit_time >= :from AND stop_visit_time < :to
                ORDER BY stop_visit_time, stop_sequence, bms_id""",
                params(tenantId, deviceId, from, to).addValue("limit", limit),
                (rs, i) -> new BmsRowDto(rs.getLong("bms_id"), rs.getLong("tenant_id"), rs.getLong("device_id"),
                        rs.getLong("stop_id"), rs.getInt("stop_sequence"), rs.getString("stop_name"),
                        rs.getBigDecimal("lat"), rs.getBigDecimal("lon"), instant(rs, "stop_visit_time"),
                        rs.getInt("passengers_boarded"), rs.getInt("passengers_alighted"), rs.getInt("passenger_count")));
    }

    private static MapSqlParameterSource params(long tenantId, long deviceId, Instant from, Instant to) {
        return new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", deviceId)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return Times.fromJdbc(rs.getObject(column, LocalDateTime.class));
    }
}
