package com.safefare.fleet.vehicle;

import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.persistence.Rows;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * dbo.vehicles (soft delete). The device fitted in a vehicle is the non-deleted dbo.devices row with that
 * vehicle_id (at most one, enforced by uq_devices_active_vehicle).
 */
@Repository
public class VehicleRepository {

    public record Values(String vehicleNumber, String vehicleType, String make, String model, Short yearOfManufacture,
                         String chassisNumber, String engineNumber, String color, String status, String remarks,
                         Short passengerCapacity) {
    }

    public record Row(long id, String vehicleNumber, String vehicleType, String make, String model,
                      Short yearOfManufacture, String chassisNumber, String engineNumber, String color, String status,
                      String remarks, Short passengerCapacity, Long deviceId, String deviceName, String terminalNo,
                      Instant createdAt, Instant updatedAt) {
    }

    public record SummaryRow(long id, String vehicleNumber, long tenantId, String vehicleType) {
    }

    private static final String COLUMNS = """
            SELECT v.id, v.vehicle_number, v.vehicle_type, v.make, v.model, v.year_of_manufacture, v.chassis_number,
                   v.engine_number, v.color, v.status, v.remarks, v.passenger_capacity, d.id AS device_id, d.name AS device_name,
                   d.terminal_no, v.created_at, v.updated_at
            FROM dbo.vehicles v
            LEFT JOIN dbo.devices d ON d.tenant_id = v.tenant_id AND d.vehicle_id = v.id AND d.deleted_at IS NULL
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public VehicleRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param assigned null = all vehicles, false = only vehicles without an active device, true = only with one
     */
    public Page<Row> search(long tenantId, String keyword, String status, String vehicleType, Boolean assigned,
                            int pageNumber, int pageSize) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("kw", keyword == null ? null : "%" + keyword.toLowerCase() + "%", Types.VARCHAR)
                .addValue("status", status, Types.VARCHAR)
                .addValue("type", vehicleType, Types.VARCHAR)
                .addValue("assigned", assigned == null ? null : (assigned ? 1 : 0), Types.INTEGER)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        String where = """
                 WHERE (:tenantId = 0 OR v.tenant_id = :tenantId) AND v.deleted_at IS NULL
                   AND (:status IS NULL OR v.status = :status)
                   AND (:type IS NULL OR v.vehicle_type = :type)
                   AND (:assigned IS NULL OR (:assigned = 1 AND d.id IS NOT NULL) OR (:assigned = 0 AND d.id IS NULL))
                   AND (:kw IS NULL OR LOWER(v.vehicle_number) LIKE :kw OR LOWER(v.make) LIKE :kw
                        OR LOWER(v.model) LIKE :kw OR LOWER(v.chassis_number) LIKE :kw OR LOWER(v.engine_number) LIKE :kw)
                """;
        Long total = jdbc.queryForObject("""
                SELECT COUNT(*) FROM dbo.vehicles v
                LEFT JOIN dbo.devices d ON d.tenant_id = v.tenant_id AND d.vehicle_id = v.id AND d.deleted_at IS NULL
                """ + where, p, Long.class);
        List<Row> rows = jdbc.queryForList(COLUMNS + where
                        + " ORDER BY v.vehicle_number, v.id OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(VehicleRepository::row).toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    /** Lightweight listing (id, number, tenant, type) of non-deleted vehicles; tenantId 0 = all tenants. */
    public Page<SummaryRow> searchSummary(long tenantId, String keyword, String vehicleType, int pageNumber, int pageSize) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("kw", keyword == null ? null : "%" + keyword.toLowerCase() + "%", Types.VARCHAR)
                .addValue("type", vehicleType, Types.VARCHAR)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        String where = """
                 WHERE (:tenantId = 0 OR v.tenant_id = :tenantId) AND v.deleted_at IS NULL
                   AND (:type IS NULL OR v.vehicle_type = :type)
                   AND (:kw IS NULL OR LOWER(v.vehicle_number) LIKE :kw)
                """;
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.vehicles v" + where, p, Long.class);
        List<SummaryRow> rows = jdbc.queryForList("SELECT v.id, v.vehicle_number, v.tenant_id, v.vehicle_type FROM dbo.vehicles v"
                        + where + " ORDER BY v.vehicle_number, v.id OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(r -> new SummaryRow(Rows.id(r, "id"), Rows.str(r, "vehicle_number"),
                        Rows.id(r, "tenant_id"), Rows.str(r, "vehicle_type"))).toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    public Optional<Row> findActive(long tenantId, long id) {
        return jdbc.queryForList(COLUMNS + " WHERE (:tenantId = 0 OR v.tenant_id = :tenantId) AND v.id = :id AND v.deleted_at IS NULL",
                Map.of("tenantId", tenantId, "id", id)).stream().map(VehicleRepository::row).findFirst();
    }

    /** The unique key (tenant_id, vehicle_number) also covers deleted rows, so they are counted too. */
    public boolean numberExists(long tenantId, String vehicleNumber) {
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM dbo.vehicles WHERE tenant_id = :tenantId AND vehicle_number = :number",
                new MapSqlParameterSource("tenantId", tenantId).addValue("number", vehicleNumber, Types.VARCHAR), Long.class);
        return n != null && n > 0;
    }

    /** Like {@link #numberExists} but ignoring the vehicle {@code exceptId} (its own number on update). */
    public boolean numberTakenByOther(long tenantId, String vehicleNumber, long exceptId) {
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM dbo.vehicles WHERE tenant_id = :tenantId AND vehicle_number = :number AND id <> :id",
                new MapSqlParameterSource("tenantId", tenantId).addValue("number", vehicleNumber, Types.VARCHAR)
                        .addValue("id", exceptId), Long.class);
        return n != null && n > 0;
    }

    public long insert(long tenantId, Values v) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.vehicles (tenant_id, vehicle_number, vehicle_type, make, model, year_of_manufacture,
                                          chassis_number, engine_number, color, status, remarks, passenger_capacity)
                OUTPUT inserted.id
                VALUES (:tenantId, :number, :type, :make, :model, :year, :chassis, :engine, :color, :status, :remarks,
                        :capacity)
                """, params(tenantId, v), Long.class);
    }

    public void update(long tenantId, long id, Values v) {
        jdbc.update("""
                UPDATE dbo.vehicles SET vehicle_number = :number, vehicle_type = :type, make = :make, model = :model,
                       year_of_manufacture = :year, chassis_number = :chassis, engine_number = :engine, color = :color,
                       status = :status, remarks = :remarks, passenger_capacity = :capacity, updated_at = SYSUTCDATETIME()
                WHERE tenant_id = :tenantId AND id = :id AND deleted_at IS NULL
                """, params(tenantId, v).addValue("id", id));
    }

    public void softDelete(long tenantId, long id) {
        jdbc.update("""
                UPDATE dbo.vehicles SET deleted_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME()
                WHERE tenant_id = :tenantId AND id = :id AND deleted_at IS NULL
                """, Map.of("tenantId", tenantId, "id", id));
    }

    private static MapSqlParameterSource params(long tenantId, Values v) {
        return new MapSqlParameterSource("tenantId", tenantId)
                .addValue("number", v.vehicleNumber(), Types.VARCHAR)
                .addValue("type", v.vehicleType(), Types.VARCHAR)
                .addValue("make", v.make(), Types.VARCHAR)
                .addValue("model", v.model(), Types.VARCHAR)
                .addValue("year", v.yearOfManufacture(), Types.SMALLINT)
                .addValue("chassis", v.chassisNumber(), Types.VARCHAR)
                .addValue("engine", v.engineNumber(), Types.VARCHAR)
                .addValue("color", v.color(), Types.VARCHAR)
                .addValue("status", v.status(), Types.VARCHAR)
                .addValue("remarks", v.remarks(), Types.VARCHAR)
                .addValue("capacity", v.passengerCapacity(), Types.SMALLINT);
    }

    private static Row row(Map<String, Object> r) {
        return new Row(Rows.id(r, "id"), Rows.str(r, "vehicle_number"), Rows.str(r, "vehicle_type"),
                Rows.str(r, "make"), Rows.str(r, "model"), Rows.small(r, "year_of_manufacture"),
                Rows.str(r, "chassis_number"), Rows.str(r, "engine_number"), Rows.str(r, "color"),
                Rows.str(r, "status"), Rows.str(r, "remarks"), Rows.small(r, "passenger_capacity"),
                Rows.lng(r, "device_id"), Rows.str(r, "device_name"),
                Rows.str(r, "terminal_no"), Rows.instant(r, "created_at"), Rows.instant(r, "updated_at"));
    }
}
