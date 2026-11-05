package com.safefare.fleet.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Audit trail of the caller's tenant (security events, user / role changes, commands, alert handling, dispatch and
 * other writes). Read-only. Times are [from, to) UTC; default last 7 days, at most 92.
 */
@RestController
@RequestMapping("/api/v1/audit-logs")
public class AuditController {

    public record AuditDto(long id, Long actorUserId, String actorName, String action, String entityType, String entityId,
                           JsonNode before, JsonNode after, String ipAddress, String requestId, Instant occurredAt) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public AuditController(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** action matches by prefix (e.g. ALERT_ or COMMAND_SEND). */
    @GetMapping
    @PreAuthorize("hasAuthority('audit.read')")
    @Transactional(readOnly = true)
    public ApiResponse<List<AuditDto>> list(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) Long actorUserId,
            @RequestParam(required = false) @Size(max = 60) String action,
            @RequestParam(required = false) @Size(max = 40) String entityType,
            @RequestParam(required = false) @Size(max = 60) String entityId,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        TimeRanges.Range range = TimeRanges.of(from, to, Duration.ofDays(7), Duration.ofDays(92));
        String where = """
                 WHERE (:tenantId = 0 OR a.tenant_id = :tenantId) AND a.occurred_at >= :from AND a.occurred_at < :to
                   AND (:actor IS NULL OR a.actor_user_id = :actor) AND (:action IS NULL OR a.action LIKE :action)
                   AND (:entityType IS NULL OR a.entity_type = :entityType) AND (:entityId IS NULL OR a.entity_id = :entityId)
                """;
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", CurrentUser.tenantId())
                .addValue("from", Times.utc(range.from()), Types.TIMESTAMP).addValue("to", Times.utc(range.to()), Types.TIMESTAMP)
                .addValue("actor", actorUserId, Types.BIGINT)
                .addValue("action", action == null || action.isBlank() ? null : escape(action.trim()) + "%", Types.VARCHAR)
                .addValue("entityType", Rows.trimToNull(entityType), Types.VARCHAR)
                .addValue("entityId", Rows.trimToNull(entityId), Types.VARCHAR)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.audit_log a" + where, p, Long.class);
        List<AuditDto> rows = jdbc.queryForList("""
                SELECT a.id, a.actor_user_id, u.display_name AS actor_name, a.action, a.entity_type, a.entity_id,
                       a.before_data, a.after_data, a.ip_address, a.request_id, a.occurred_at
                FROM dbo.audit_log a LEFT JOIN dbo.users u ON u.id = a.actor_user_id""" + where
                + " ORDER BY a.occurred_at DESC, a.id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(r -> new AuditDto(Rows.id(r, "id"), Rows.lng(r, "actor_user_id"), Rows.str(r, "actor_name"),
                        Rows.str(r, "action"), Rows.str(r, "entity_type"), Rows.str(r, "entity_id"),
                        json(Rows.str(r, "before_data")), json(Rows.str(r, "after_data")), Rows.str(r, "ip_address"),
                        Rows.str(r, "request_id"), Rows.instant(r, "occurred_at")))
                .toList();
        return ApiResponse.page(PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total));
    }

    private JsonNode json(String value) {
        if (value == null) {
            return null;
        }
        try {
            return mapper.readTree(value);
        } catch (JsonProcessingException e) {
            return mapper.getNodeFactory().textNode(value);
        }
    }

    private static String escape(String value) {
        return value.replace("[", "[[]").replace("%", "[%]").replace("_", "[_]");
    }
}
