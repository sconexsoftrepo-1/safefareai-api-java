package com.safefare.fleet.maintenance;

import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Maintenance reminders (BFF feature) and expiry reminders (feature "Expiry reminders": 3, 7 or 30 days before the
 * vendor service expires). Reminders are dated (due_date) or mileage-based (due_mileage_km, compared with the latest
 * odometer reading). Upcoming items also include the service expiry, insurance and maintenance dates stored on the
 * device record (vendor 1.4).
 */
@Service
public class MaintenanceService {

    public record ReminderRequest(@NotNull Long deviceId,
                                  @NotBlank @Pattern(regexp = "INSURANCE|SERVICE|MILEAGE|SERVICE_EXPIRY") String reminderType,
                                  LocalDate dueDate,
                                  @DecimalMin("0") @Digits(integer = 11, fraction = 1) BigDecimal dueMileageKm) {
    }

    public record ReminderDto(long id, long deviceId, String deviceName, String terminalNo,
                              @Schema(allowableValues = {"INSURANCE", "SERVICE", "MILEAGE", "SERVICE_EXPIRY"}) String reminderType,
                              LocalDate dueDate, BigDecimal dueMileageKm, BigDecimal currentMileageKm,
                              @Schema(allowableValues = {"OPEN", "NOTIFIED", "DONE", "CANCELLED"}) String status,
                              Long daysLeft, BigDecimal kmLeft, boolean overdue, Instant notifiedAt, Instant completedAt,
                              Instant createdAt) {
    }

    /**
     * @param source REMINDER (a maintenance reminder) or DEVICE (a date on the device record)
     * @param kind   SERVICE_EXPIRY, INSURANCE, MAINTENANCE, SERVICE or MILEAGE
     */
    public record UpcomingDto(@Schema(allowableValues = {"REMINDER", "DEVICE"}) String source, Long reminderId,
                              long deviceId, String deviceName, String terminalNo, String kind, LocalDate dueDate,
                              BigDecimal dueMileageKm, BigDecimal kmLeft, Long daysLeft, boolean overdue) {
    }

    private static final Set<String> OPEN = Set.of("OPEN", "NOTIFIED");

    private static final String SELECT = """
            SELECT m.id, m.device_id, d.name AS device_name, d.terminal_no, m.reminder_type, m.due_date, m.due_mileage_km,
                   s.mileage_km AS current_mileage, m.status, m.notified_at, m.completed_at, m.created_at
            FROM dbo.maintenance_reminders m
            JOIN dbo.devices d ON d.id = m.device_id
            LEFT JOIN dbo.device_latest_state s ON s.device_id = m.device_id
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final DeviceRepository devices;
    private final AuditService audit;

    public MaintenanceService(NamedParameterJdbcTemplate jdbc, DeviceRepository devices, AuditService audit) {
        this.jdbc = jdbc;
        this.devices = devices;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public Page<ReminderDto> list(long tenantId, String status, Long deviceId, String type, int pageNumber, int pageSize) {
        String where = """
                 WHERE (:tenantId = 0 OR m.tenant_id = :tenantId) AND d.deleted_at IS NULL AND (:status IS NULL OR m.status = :status)
                   AND (:deviceId IS NULL OR m.device_id = :deviceId) AND (:type IS NULL OR m.reminder_type = :type)
                """;
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("status", status, Types.VARCHAR).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("type", type, Types.VARCHAR)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        Long total = jdbc.queryForObject("""
                SELECT COUNT(*) FROM dbo.maintenance_reminders m JOIN dbo.devices d ON d.id = m.device_id""" + where, p, Long.class);
        List<ReminderDto> rows = jdbc.queryForList(SELECT + where
                        + " ORDER BY CASE WHEN m.due_date IS NULL THEN 1 ELSE 0 END, m.due_date, m.id OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(MaintenanceService::dto).toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    @Transactional(readOnly = true)
    public ReminderDto get(long tenantId, long id) {
        return jdbc.queryForList(SELECT + " WHERE (:tenantId = 0 OR m.tenant_id = :tenantId) AND m.id = :id", Map.of("tenantId", tenantId, "id", id))
                .stream().map(MaintenanceService::dto).findFirst().orElseThrow(() -> ApiException.notFound("Maintenance reminder"));
    }

    @Transactional
    public ReminderDto create(AuthPrincipal actor, ReminderRequest req) {
        long tenantId = actor.tenantId();
        validate(tenantId, req);
        Long id = jdbc.queryForObject("""
                INSERT INTO dbo.maintenance_reminders (tenant_id, device_id, reminder_type, due_date, due_mileage_km)
                OUTPUT inserted.id VALUES (:tenantId, :deviceId, :type, :dueDate, :dueKm)
                """, values(tenantId, req), Long.class);
        audit.record(tenantId, actor.userId(), "MAINTENANCE_CREATE", "MAINTENANCE_REMINDER", id, null,
                Map.of("deviceId", req.deviceId(), "type", req.reminderType()));
        return get(tenantId, id);
    }

    /** Editing an open reminder resets it to OPEN so it is notified again for the new due point. */
    @Transactional
    public ReminderDto update(AuthPrincipal actor, long id, ReminderRequest req) {
        long tenantId = actor.tenantId();
        ReminderDto before = get(tenantId, id);
        if (!OPEN.contains(before.status())) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "A reminder that is " + before.status() + " cannot be edited");
        }
        validate(tenantId, req);
        jdbc.update("""
                UPDATE dbo.maintenance_reminders SET device_id = :deviceId, reminder_type = :type, due_date = :dueDate,
                       due_mileage_km = :dueKm, status = 'OPEN', notified_at = NULL
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id
                """, values(tenantId, req).addValue("id", id));
        audit.record(tenantId, actor.userId(), "MAINTENANCE_UPDATE", "MAINTENANCE_REMINDER", id,
                Map.of("type", before.reminderType()), Map.of("type", req.reminderType()));
        return get(tenantId, id);
    }

    /** OPEN or NOTIFIED to DONE (completed) or CANCELLED. */
    @Transactional
    public ReminderDto close(AuthPrincipal actor, long id, boolean done) {
        long tenantId = actor.tenantId();
        ReminderDto before = get(tenantId, id);
        String to = done ? "DONE" : "CANCELLED";
        int n = jdbc.update("""
                UPDATE dbo.maintenance_reminders SET status = :to, completed_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND status IN ('OPEN','NOTIFIED')
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("id", id).addValue("to", to)
                .addValue("now", done ? Times.utc(Times.now()) : null, Types.TIMESTAMP));
        if (n == 0) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "The reminder is " + before.status());
        }
        audit.record(tenantId, actor.userId(), "MAINTENANCE_" + to, "MAINTENANCE_REMINDER", id,
                Map.of("status", before.status()), Map.of("status", to));
        return get(tenantId, id);
    }

    /**
     * Everything due within {@code withinDays} (default 30; use 3, 7 or 30 for the expiry reminder settings),
     * including overdue items: open reminders by date, mileage reminders within {@code withinKm} of the latest
     * odometer, and the expiry / insurance / maintenance dates on the device records.
     */
    @Transactional(readOnly = true)
    public List<UpcomingDto> upcoming(long tenantId, int withinDays, int withinKm, Long deviceId) {
        LocalDate today = TimeRanges.todayUtc();
        LocalDate limit = today.plusDays(withinDays);
        List<UpcomingDto> out = new ArrayList<>();
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", deviceId, Types.BIGINT)
                .addValue("limit", Rows.sqlDate(limit), Types.DATE).addValue("km", withinKm);
        jdbc.queryForList(SELECT + """
                 WHERE (:tenantId = 0 OR m.tenant_id = :tenantId) AND d.deleted_at IS NULL AND m.status IN ('OPEN','NOTIFIED')
                   AND (:deviceId IS NULL OR m.device_id = :deviceId)
                   AND ((m.due_date IS NOT NULL AND m.due_date <= :limit)
                        OR (m.due_mileage_km IS NOT NULL AND s.mileage_km IS NOT NULL AND m.due_mileage_km - s.mileage_km <= :km))
                """, p).stream().map(MaintenanceService::dto).forEach(r -> out.add(new UpcomingDto("REMINDER", r.id(),
                r.deviceId(), r.deviceName(), r.terminalNo(), r.reminderType(), r.dueDate(), r.dueMileageKm(), r.kmLeft(),
                r.daysLeft(), r.overdue())));

        Instant until = limit.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        jdbc.queryForList("""
                SELECT id, name, terminal_no, expires_at, insurance_due_at, maintenance_due_at FROM dbo.devices
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND deleted_at IS NULL AND (:deviceId IS NULL OR id = :deviceId)
                  AND (expires_at < :until OR insurance_due_at < :until OR maintenance_due_at < :until)
                """, p.addValue("until", Times.utc(until), Types.TIMESTAMP)).forEach(r -> {
            device(out, r, "expires_at", "SERVICE_EXPIRY", until, today);
            device(out, r, "insurance_due_at", "INSURANCE", until, today);
            device(out, r, "maintenance_due_at", "MAINTENANCE", until, today);
        });
        out.sort(Comparator.comparing((UpcomingDto u) -> u.daysLeft() == null ? Long.MAX_VALUE : u.daysLeft())
                .thenComparing(UpcomingDto::deviceName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        return out;
    }

    private static void device(List<UpcomingDto> out, Map<String, Object> r, String column, String kind, Instant until,
                               LocalDate today) {
        Instant at = Rows.instant(r, column);
        if (at == null || !at.isBefore(until)) {
            return;
        }
        LocalDate due = at.atZone(ZoneOffset.UTC).toLocalDate();
        long days = ChronoUnit.DAYS.between(today, due);
        out.add(new UpcomingDto("DEVICE", null, Rows.id(r, "id"), Rows.str(r, "name"), Rows.str(r, "terminal_no"), kind,
                due, null, null, days, days < 0));
    }

    private void validate(long tenantId, ReminderRequest req) {
        devices.findActive(tenantId, req.deviceId())
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_REFERENCE, "deviceId does not exist"));
        if (req.dueDate() == null && req.dueMileageKm() == null) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "dueDate or dueMileageKm is required");
        }
        if ("MILEAGE".equals(req.reminderType()) && req.dueMileageKm() == null) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "dueMileageKm is required for MILEAGE reminders");
        }
    }

    private static MapSqlParameterSource values(long tenantId, ReminderRequest req) {
        return new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", req.deviceId(), Types.BIGINT)
                .addValue("type", req.reminderType(), Types.VARCHAR)
                .addValue("dueDate", req.dueDate() == null ? null : Rows.sqlDate(req.dueDate()), Types.DATE)
                .addValue("dueKm", req.dueMileageKm(), Types.DECIMAL);
    }

    private static ReminderDto dto(Map<String, Object> r) {
        LocalDate due = Rows.date(r, "due_date");
        BigDecimal dueKm = Rows.decimal(r, "due_mileage_km");
        BigDecimal current = Rows.decimal(r, "current_mileage");
        Long daysLeft = due == null ? null : ChronoUnit.DAYS.between(TimeRanges.todayUtc(), due);
        BigDecimal kmLeft = dueKm == null || current == null ? null : dueKm.subtract(current);
        String status = Rows.str(r, "status");
        boolean overdue = OPEN.contains(status)
                && ((daysLeft != null && daysLeft < 0) || (kmLeft != null && kmLeft.signum() < 0));
        return new ReminderDto(Rows.id(r, "id"), Rows.id(r, "device_id"), Rows.str(r, "device_name"), Rows.str(r, "terminal_no"),
                Rows.str(r, "reminder_type"), due, dueKm, current, status, daysLeft, kmLeft, overdue,
                Rows.instant(r, "notified_at"), Rows.instant(r, "completed_at"), Rows.instant(r, "created_at"));
    }
}
