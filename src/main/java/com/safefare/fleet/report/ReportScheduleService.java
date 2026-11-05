package com.safefare.fleet.report;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.report.ReportExportService.ExportFile;
import com.safefare.fleet.report.ReportExportService.Format;
import com.safefare.fleet.report.ReportExportService.ReportType;
import com.safefare.fleet.security.AuthPrincipal;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * Scheduled reports (feature "Scheduled report email / PDF"). Schedules are stored with a cron expression (UTC) and
 * recipients; {@code run} generates the report now for the schedule's period and records a job. Automatic runs and
 * email delivery need a mail server and a scheduler decision, so they are not active yet.
 */
@Service
public class ReportScheduleService {

    /**
     * @param cronExpr   Spring 6-field cron in UTC, e.g. "0 0 6 * * MON" (Mondays 06:00)
     * @param periodDays the report covers the last N days at run time (1-31)
     */
    public record ScheduleRequest(@NotBlank @Size(max = 150) String name, @NotNull ReportType reportType,
                                  @NotNull Format format, @NotBlank @Size(max = 60) String cronExpr,
                                  @NotNull @Min(1) @Max(31) Integer periodDays, @Size(max = 100) List<Long> deviceIds,
                                  @NotEmpty @Size(max = 20) List<@Email @NotBlank String> recipients, Boolean enabled) {
    }

    public record Params(int periodDays, List<Long> deviceIds) {
    }

    public record ScheduleDto(long id, String name, ReportType reportType, Format format, String cronExpr, int periodDays,
                              List<Long> deviceIds, List<String> recipients, boolean enabled, Instant nextRunAt,
                              Instant lastRunAt, Long createdBy, Instant createdAt, Instant updatedAt) {
    }

    private static final String SELECT = """
            SELECT id, name, report_type, format, cron_expr, params, recipients, enabled, last_run_at, created_by,
                   created_at, updated_at FROM dbo.report_schedules
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final ReportExportService exports;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public ReportScheduleService(NamedParameterJdbcTemplate jdbc, ReportExportService exports, AuditService audit,
                                 ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.exports = exports;
        this.audit = audit;
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public Page<ScheduleDto> list(long tenantId, int pageNumber, int pageSize) {
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.report_schedules WHERE (:tenantId = 0 OR tenant_id = :tenantId)",
                Map.of("tenantId", tenantId), Long.class);
        List<ScheduleDto> rows = jdbc.queryForList(SELECT
                        + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) ORDER BY name, id OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY",
                new MapSqlParameterSource("tenantId", tenantId).addValue("offset", PageRequests.offset(pageNumber, pageSize))
                        .addValue("size", pageSize)).stream().map(this::dto).toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    @Transactional(readOnly = true)
    public ScheduleDto get(long tenantId, long id) {
        return jdbc.queryForList(SELECT + " WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id", Map.of("tenantId", tenantId, "id", id))
                .stream().map(this::dto).findFirst().orElseThrow(() -> ApiException.notFound("Report schedule"));
    }

    @Transactional
    public ScheduleDto create(AuthPrincipal actor, ScheduleRequest req) {
        long tenantId = actor.tenantId();
        validate(req);
        Long id = jdbc.queryForObject("""
                INSERT INTO dbo.report_schedules (tenant_id, created_by, name, report_type, params, format, cron_expr,
                                                  recipients, enabled)
                OUTPUT inserted.id
                VALUES (:tenantId, :userId, :name, :type, :params, :format, :cron, :recipients, :enabled)
                """, values(tenantId, req).addValue("userId", actor.userId()), Long.class);
        audit.record(tenantId, actor.userId(), "REPORT_SCHEDULE_CREATE", "REPORT_SCHEDULE", id, null,
                Map.of("name", req.name(), "type", req.reportType().name()));
        return get(tenantId, id);
    }

    @Transactional
    public ScheduleDto update(AuthPrincipal actor, long id, ScheduleRequest req) {
        long tenantId = actor.tenantId();
        ScheduleDto before = get(tenantId, id);
        validate(req);
        jdbc.update("""
                UPDATE dbo.report_schedules SET name = :name, report_type = :type, params = :params, format = :format,
                       cron_expr = :cron, recipients = :recipients, enabled = :enabled, updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id
                """, values(tenantId, req).addValue("id", id).addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
        audit.record(tenantId, actor.userId(), "REPORT_SCHEDULE_UPDATE", "REPORT_SCHEDULE", id,
                Map.of("name", before.name()), Map.of("name", req.name(), "type", req.reportType().name()));
        return get(tenantId, id);
    }

    /** Deletes the schedule; its past jobs keep their records (schedule_id becomes null). */
    @Transactional
    public void delete(AuthPrincipal actor, long id) {
        long tenantId = actor.tenantId();
        ScheduleDto before = get(tenantId, id);
        jdbc.update("DELETE FROM dbo.report_schedules WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id", Map.of("tenantId", tenantId, "id", id));
        audit.record(tenantId, actor.userId(), "REPORT_SCHEDULE_DELETE", "REPORT_SCHEDULE", id, Map.of("name", before.name()), null);
    }

    /** Generates the schedule's report now (last periodDays days) and records a DONE / FAILED job. */
    @Transactional(noRollbackFor = ApiException.class)
    public ExportFile run(AuthPrincipal actor, long id) {
        long tenantId = actor.tenantId();
        ScheduleDto s = get(tenantId, id);
        if (s.reportType() == null) {
            throw new ApiException(ErrorCode.INVALID_VALUE,
                    "This schedule has an unsupported report type; edit it and choose a supported type");
        }
        Instant to = Times.now();
        Instant from = to.minus(Duration.ofDays(s.periodDays()));
        Instant started = Times.now();
        try {
            ExportFile file = exports.export(tenantId, s.reportType(), s.format(), from, to,
                    s.deviceIds().isEmpty() ? null : s.deviceIds(), null);
            job(tenantId, s, actor.userId(), "DONE", (long) file.content().length, null, started);
            return file;
        } catch (ApiException e) {
            job(tenantId, s, actor.userId(), "FAILED", null, e.getMessage(), started);
            throw e;
        }
    }

    private void job(long tenantId, ScheduleDto s, long userId, String status, Long size, String error, Instant started) {
        Instant now = Times.now();
        jdbc.update("""
                INSERT INTO dbo.report_jobs (tenant_id, schedule_id, requested_by, report_type, params, format, status,
                                             size_bytes, error, started_at, completed_at)
                VALUES (:tenantId, :scheduleId, :userId, :type, :params, :format, :status, :size, :error, :started, :now)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("scheduleId", s.id()).addValue("userId", userId)
                .addValue("type", s.reportType().name()).addValue("params", json(new Params(s.periodDays(), s.deviceIds())))
                .addValue("format", s.format().name()).addValue("status", status).addValue("size", size, Types.BIGINT)
                .addValue("error", Rows.truncate(error, 500), Types.VARCHAR)
                .addValue("started", Times.utc(started), Types.TIMESTAMP).addValue("now", Times.utc(now), Types.TIMESTAMP));
        jdbc.update("UPDATE dbo.report_schedules SET last_run_at = :now WHERE id = :id",
                new MapSqlParameterSource("id", s.id()).addValue("now", Times.utc(now), Types.TIMESTAMP));
    }

    private static void validate(ScheduleRequest req) {
        if (!CronExpression.isValidExpression(req.cronExpr().trim())) {
            throw new ApiException(ErrorCode.INVALID_VALUE,
                    "cronExpr must be a 6-field cron expression (second minute hour day month weekday), e.g. 0 0 6 * * MON");
        }
    }

    private MapSqlParameterSource values(long tenantId, ScheduleRequest req) {
        return new MapSqlParameterSource("tenantId", tenantId).addValue("name", req.name().trim(), Types.VARCHAR)
                .addValue("type", req.reportType().name(), Types.VARCHAR)
                .addValue("params", json(new Params(req.periodDays(), req.deviceIds() == null ? List.of() : req.deviceIds())), Types.NVARCHAR)
                .addValue("format", req.format().name(), Types.VARCHAR).addValue("cron", req.cronExpr().trim(), Types.VARCHAR)
                .addValue("recipients", json(req.recipients().stream().map(String::trim).distinct().toList()), Types.NVARCHAR)
                .addValue("enabled", req.enabled() == null || req.enabled(), Types.BIT);
    }

    private ScheduleDto dto(Map<String, Object> r) {
        Params params = read(Rows.str(r, "params"), Params.class, new Params(1, List.of()));
        String[] recipients = read(Rows.str(r, "recipients"), String[].class, new String[0]);
        String cron = Rows.str(r, "cron_expr");
        boolean enabled = Boolean.TRUE.equals(Rows.bool(r, "enabled"));
        // A legacy row with a type this version does not support (e.g. sample FLEET_SUMMARY) must not break the list.
        return new ScheduleDto(Rows.id(r, "id"), Rows.str(r, "name"), reportType(Rows.str(r, "report_type")),
                Format.valueOf(Rows.str(r, "format")), cron, params.periodDays(),
                params.deviceIds() == null ? List.of() : params.deviceIds(), List.of(recipients), enabled,
                enabled ? next(cron) : null, Rows.instant(r, "last_run_at"), Rows.lng(r, "created_by"),
                Rows.instant(r, "created_at"), Rows.instant(r, "updated_at"));
    }

    /** Null for a stored type this version does not support. */
    private static ReportType reportType(String value) {
        try {
            return value == null ? null : ReportType.valueOf(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Instant next(String cron) {
        try {
            LocalDateTime next = CronExpression.parse(cron).next(LocalDateTime.now(ZoneOffset.UTC));
            return next == null ? null : next.toInstant(ZoneOffset.UTC);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private <T> T read(String value, Class<T> type, T fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            T parsed = mapper.readValue(value, type);
            return parsed == null ? fallback : parsed;
        } catch (JsonProcessingException e) {
            return fallback;
        }
    }
}
