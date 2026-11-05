package com.safefare.fleet.driver;

import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** dbo.drivers (soft delete) and dbo.device_driver_assignments (driver-vehicle periods, open-ended while assigned_to is null). */
@Repository
public class DriverRepository {

    public record Values(Long userId, String name, String licenceNo, String licenceClass, LocalDate licenceIssuedOn,
                         LocalDate licenceExpiresOn, String icCardNo, String phone, String email, String gender,
                         String address, LocalDate dateOfBirth, String emergencyContactName,
                         String emergencyContactPhone, LocalDate hiredOn, String remark, String status) {
    }

    public record Row(long id, Long userId, String name, String licenceNo, String licenceClass, LocalDate licenceIssuedOn,
                      LocalDate licenceExpiresOn, String icCardNo, String phone, String email, String gender,
                      String address, LocalDate dateOfBirth, String emergencyContactName, String emergencyContactPhone,
                      LocalDate hiredOn, String remark, String status, Instant createdAt, Instant updatedAt) {
    }

    public record AssignmentRow(long id, long deviceId, String deviceName, String terminalNo, long driverId,
                                String driverName, Instant assignedFrom, Instant assignedTo, String source) {
    }

    /** Far-future bound used for open-ended periods in overlap checks. */
    static final Instant OPEN_END = Instant.parse("9999-01-01T00:00:00Z");

    private static final String COLUMNS = """
            SELECT id, user_id, name, licence_no, licence_class, licence_issued_on, licence_expires_on, ic_card_no, phone,
                   email, gender, address, date_of_birth, emergency_contact_name, emergency_contact_phone, hired_on, remark,
                   status, created_at, updated_at FROM dbo.drivers
            """;

    private static final String ASSIGNMENT_COLUMNS = """
            SELECT x.id, x.device_id, d.name AS device_name, d.terminal_no, x.driver_id, r.name AS driver_name,
                   x.assigned_from, x.assigned_to, x.source
            FROM dbo.device_driver_assignments x
            JOIN dbo.devices d ON d.id = x.device_id
            JOIN dbo.drivers r ON r.id = x.driver_id
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public DriverRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Page<Row> search(long tenantId, String keyword, String status, int pageNumber, int pageSize) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("kw", keyword == null ? null : "%" + keyword.toLowerCase() + "%", Types.VARCHAR)
                .addValue("status", status, Types.VARCHAR)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        String where = """
                 WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL AND (:status IS NULL OR status = :status)
                   AND (:kw IS NULL OR LOWER(name) LIKE :kw OR phone LIKE :kw OR LOWER(licence_no) LIKE :kw
                        OR LOWER(ic_card_no) LIKE :kw OR LOWER(email) LIKE :kw)
                """;
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.drivers" + where, p, Long.class);
        List<Row> rows = jdbc.queryForList(COLUMNS + where + " ORDER BY name, id OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(DriverRepository::row).toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    public Optional<Row> findActive(long tenantId, long id) {
        return jdbc.queryForList(COLUMNS + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND deleted_at IS NULL",
                Map.of("tenantId", tenantId, "id", id)).stream().map(DriverRepository::row).findFirst();
    }

    public Optional<Row> findByUser(long tenantId, long userId) {
        return jdbc.queryForList(COLUMNS + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND user_id = :userId AND deleted_at IS NULL",
                Map.of("tenantId", tenantId, "userId", userId)).stream().map(DriverRepository::row).findFirst();
    }

    public List<Row> findAllActive(long tenantId) {
        return jdbc.queryForList(COLUMNS + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL AND status = 'ACTIVE' ORDER BY name, id",
                Map.of("tenantId", tenantId)).stream().map(DriverRepository::row).toList();
    }

    /** Drivers whose licence expires on or before {@code until} (already expired ones included). */
    public List<Row> licenceExpiringBy(long tenantId, LocalDate until) {
        return jdbc.queryForList(COLUMNS + """
                 WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL AND licence_expires_on IS NOT NULL
                   AND licence_expires_on <= :until ORDER BY licence_expires_on, name
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("until", Rows.sqlDate(until), Types.DATE))
                .stream().map(DriverRepository::row).toList();
    }

    public boolean userLinkedElsewhere(long tenantId, long userId, Long exceptDriverId) {
        Long n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM dbo.drivers WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND user_id = :userId AND deleted_at IS NULL
                  AND (:except IS NULL OR id <> :except)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("userId", userId)
                .addValue("except", exceptDriverId, Types.BIGINT), Long.class);
        return n != null && n > 0;
    }

    public long insert(long tenantId, Values v) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.drivers (tenant_id, user_id, name, licence_no, licence_class, licence_issued_on,
                                         licence_expires_on, ic_card_no, phone, email, gender, address, date_of_birth,
                                         emergency_contact_name, emergency_contact_phone, hired_on, remark, status)
                OUTPUT inserted.id
                VALUES (:tenantId, :userId, :name, :licenceNo, :licenceClass, :issued, :expires, :card, :phone, :email,
                        :gender, :address, :dob, :ecName, :ecPhone, :hired, :remark, :status)
                """, params(tenantId, v), Long.class);
    }

    public void update(long tenantId, long id, Values v) {
        jdbc.update("""
                UPDATE dbo.drivers SET user_id = :userId, name = :name, licence_no = :licenceNo, licence_class = :licenceClass,
                       licence_issued_on = :issued, licence_expires_on = :expires, ic_card_no = :card, phone = :phone,
                       email = :email, gender = :gender, address = :address, date_of_birth = :dob,
                       emergency_contact_name = :ecName, emergency_contact_phone = :ecPhone, hired_on = :hired,
                       remark = :remark, status = :status, updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND deleted_at IS NULL
                """, params(tenantId, v).addValue("id", id).addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    /** Self-service contact fields (driver mobile app). */
    public void updateContact(long tenantId, long id, String phone, String email, String address, String ecName, String ecPhone) {
        jdbc.update("""
                UPDATE dbo.drivers SET phone = :phone, email = :email, address = :address, emergency_contact_name = :ecName,
                       emergency_contact_phone = :ecPhone, updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND deleted_at IS NULL
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("id", id)
                .addValue("phone", phone, Types.VARCHAR).addValue("email", email, Types.NVARCHAR)
                .addValue("address", address, Types.NVARCHAR).addValue("ecName", ecName, Types.VARCHAR)
                .addValue("ecPhone", ecPhone, Types.VARCHAR).addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    public void softDelete(long tenantId, long id) {
        jdbc.update("UPDATE dbo.drivers SET deleted_at = :now, updated_at = :now WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id",
                new MapSqlParameterSource("tenantId", tenantId).addValue("id", id)
                        .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    // ---- assignments --------------------------------------------------------------------------------

    public List<AssignmentRow> assignmentsOfDriver(long tenantId, long driverId) {
        return jdbc.queryForList(ASSIGNMENT_COLUMNS + " WHERE (:tenantId = 0 OR x.tenant_id = :tenantId) AND x.driver_id = :id ORDER BY x.assigned_from DESC",
                Map.of("tenantId", tenantId, "id", driverId)).stream().map(DriverRepository::assignment).toList();
    }

    public List<AssignmentRow> assignmentsOfDevice(long tenantId, long deviceId) {
        return jdbc.queryForList(ASSIGNMENT_COLUMNS + " WHERE (:tenantId = 0 OR x.tenant_id = :tenantId) AND x.device_id = :id ORDER BY x.assigned_from DESC",
                Map.of("tenantId", tenantId, "id", deviceId)).stream().map(DriverRepository::assignment).toList();
    }

    public Optional<AssignmentRow> assignment(long tenantId, long id) {
        return jdbc.queryForList(ASSIGNMENT_COLUMNS + " WHERE (:tenantId = 0 OR x.tenant_id = :tenantId) AND x.id = :id",
                Map.of("tenantId", tenantId, "id", id)).stream().map(DriverRepository::assignment).findFirst();
    }

    /** The assignment covering {@code at} for a driver (current vehicle). */
    public Optional<AssignmentRow> currentOfDriver(long tenantId, long driverId, Instant at) {
        return jdbc.queryForList(ASSIGNMENT_COLUMNS + """
                 WHERE (:tenantId = 0 OR x.tenant_id = :tenantId) AND x.driver_id = :id AND x.assigned_from <= :at
                   AND (x.assigned_to IS NULL OR x.assigned_to > :at) ORDER BY x.assigned_from DESC
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("id", driverId)
                .addValue("at", Times.utc(at), Types.TIMESTAMP)).stream().map(DriverRepository::assignment).findFirst();
    }

    /** The assignment covering {@code at} for a device (current driver). */
    public Optional<AssignmentRow> currentOfDevice(long tenantId, long deviceId, Instant at) {
        return jdbc.queryForList(ASSIGNMENT_COLUMNS + """
                 WHERE (:tenantId = 0 OR x.tenant_id = :tenantId) AND x.device_id = :id AND x.assigned_from <= :at
                   AND (x.assigned_to IS NULL OR x.assigned_to > :at) ORDER BY x.assigned_from DESC
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("id", deviceId)
                .addValue("at", Times.utc(at), Types.TIMESTAMP)).stream().map(DriverRepository::assignment).findFirst();
    }

    /** Assignments of the device (to another driver) or of the driver (to another device) that overlap [from, to). */
    public List<AssignmentRow> overlapping(long tenantId, long deviceId, long driverId, Instant from, Instant to) {
        return jdbc.queryForList(ASSIGNMENT_COLUMNS + """
                 WHERE (:tenantId = 0 OR x.tenant_id = :tenantId) AND (x.device_id = :deviceId OR x.driver_id = :driverId)
                   AND x.assigned_from < :to AND (x.assigned_to IS NULL OR x.assigned_to > :from)
                 ORDER BY x.assigned_from
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", deviceId)
                .addValue("driverId", driverId).addValue("from", Times.utc(from), Types.TIMESTAMP)
                .addValue("to", Times.utc(to == null ? OPEN_END : to), Types.TIMESTAMP))
                .stream().map(DriverRepository::assignment).toList();
    }

    public long insertAssignment(long tenantId, long deviceId, long driverId, Instant from, Instant to) {
        return jdbc.queryForObject("""
                INSERT INTO dbo.device_driver_assignments (tenant_id, device_id, driver_id, assigned_from, assigned_to, source)
                OUTPUT inserted.id VALUES (:tenantId, :deviceId, :driverId, :from, :to, 'MANUAL')
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", deviceId)
                .addValue("driverId", driverId).addValue("from", Times.utc(from), Types.TIMESTAMP)
                .addValue("to", Times.utc(to), Types.TIMESTAMP), Long.class);
    }

    public void endAssignment(long tenantId, long id, Instant at) {
        jdbc.update("UPDATE dbo.device_driver_assignments SET assigned_to = :at WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id",
                new MapSqlParameterSource("tenantId", tenantId).addValue("id", id).addValue("at", Times.utc(at), Types.TIMESTAMP));
    }

    /** Ends every open or future-ending assignment of a driver at {@code at} (used when a driver is deleted). */
    public void endAllOfDriver(long tenantId, long driverId, Instant at) {
        jdbc.update("""
                UPDATE dbo.device_driver_assignments SET assigned_to = :at
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND driver_id = :id AND assigned_from < :at AND (assigned_to IS NULL OR assigned_to > :at)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("id", driverId)
                .addValue("at", Times.utc(at), Types.TIMESTAMP));
    }

    public long countOpenDispatches(long tenantId, long driverId) {
        Long n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM dbo.dispatches WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND driver_id = :id
                  AND status IN ('ASSIGNED','ACCEPTED','IN_PROGRESS')
                """, Map.of("tenantId", tenantId, "id", driverId), Long.class);
        return n == null ? 0 : n;
    }

    private static MapSqlParameterSource params(long tenantId, Values v) {
        return new MapSqlParameterSource("tenantId", tenantId).addValue("userId", v.userId(), Types.BIGINT)
                .addValue("name", v.name(), Types.VARCHAR).addValue("licenceNo", v.licenceNo(), Types.VARCHAR)
                .addValue("licenceClass", v.licenceClass(), Types.VARCHAR)
                .addValue("issued", Rows.sqlDate(v.licenceIssuedOn()), Types.DATE)
                .addValue("expires", Rows.sqlDate(v.licenceExpiresOn()), Types.DATE)
                .addValue("card", v.icCardNo(), Types.VARCHAR).addValue("phone", v.phone(), Types.VARCHAR)
                .addValue("email", v.email(), Types.NVARCHAR).addValue("gender", v.gender(), Types.CHAR)
                .addValue("address", v.address(), Types.NVARCHAR).addValue("dob", Rows.sqlDate(v.dateOfBirth()), Types.DATE)
                .addValue("ecName", v.emergencyContactName(), Types.VARCHAR)
                .addValue("ecPhone", v.emergencyContactPhone(), Types.VARCHAR)
                .addValue("hired", Rows.sqlDate(v.hiredOn()), Types.DATE).addValue("remark", v.remark(), Types.VARCHAR)
                .addValue("status", v.status(), Types.VARCHAR);
    }

    private static Row row(Map<String, Object> r) {
        return new Row(Rows.id(r, "id"), Rows.lng(r, "user_id"), Rows.str(r, "name"), Rows.str(r, "licence_no"),
                Rows.str(r, "licence_class"), Rows.date(r, "licence_issued_on"), Rows.date(r, "licence_expires_on"),
                Rows.str(r, "ic_card_no"), Rows.str(r, "phone"), Rows.str(r, "email"), Rows.str(r, "gender"),
                Rows.str(r, "address"), Rows.date(r, "date_of_birth"), Rows.str(r, "emergency_contact_name"),
                Rows.str(r, "emergency_contact_phone"), Rows.date(r, "hired_on"), Rows.str(r, "remark"),
                Rows.str(r, "status"), Rows.instant(r, "created_at"), Rows.instant(r, "updated_at"));
    }

    private static AssignmentRow assignment(Map<String, Object> r) {
        return new AssignmentRow(Rows.id(r, "id"), Rows.id(r, "device_id"), Rows.str(r, "device_name"),
                Rows.str(r, "terminal_no"), Rows.id(r, "driver_id"), Rows.str(r, "driver_name"),
                Rows.instant(r, "assigned_from"), Rows.instant(r, "assigned_to"), Rows.str(r, "source"));
    }
}
