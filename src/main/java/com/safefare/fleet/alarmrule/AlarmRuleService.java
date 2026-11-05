package com.safefare.fleet.alarmrule;

import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Alarm linkage rules (feature "Alarm linkage rules", no vendor API): per alarm type and optional device group,
 * whether alarms are hidden, only displayed, processed (automatically or manually) or treated as high priority
 * (5-step closure). Rules with a lower priority number win. Validation mirrors the DB CHECK constraints.
 */
@Service
public class AlarmRuleService {

    public record AlarmRuleRequest(
            @NotBlank @Size(max = 120) String name,
            @NotBlank @Pattern(regexp = "HIDE|DISPLAY_ONLY|PROCESS|HIGH_PRIORITY") String handlingMode,
            @Pattern(regexp = "AUTO|MANUAL") String processMode,
            @Pattern(regexp = "CONFIRMED_ALARM|FALSE_POSITIVE|TEST|DISPATCH_EMERGENCY|DISPATCH_TERMINAL|VOICE_COMMAND")
            String autoOutcome,
            Boolean popupEnabled, Boolean notifyEnabled, Boolean soundEnabled, Boolean enabled,
            Long groupId,
            @Min(1) @Max(1000) Integer priority,
            @NotEmpty @Size(max = 500) List<Integer> alarmTypeIds) {
    }

    public record AlarmTypeRef(int id, String label, Short category) {
    }

    public record AlarmRuleDto(long id, String name,
                               @Schema(allowableValues = {"HIDE", "DISPLAY_ONLY", "PROCESS", "HIGH_PRIORITY"}) String handlingMode,
                               @Schema(allowableValues = {"AUTO", "MANUAL"}) String processMode, String autoOutcome,
                               boolean popupEnabled, boolean notifyEnabled, boolean soundEnabled, Long groupId,
                               String groupName, int priority, boolean enabled, List<AlarmTypeRef> alarmTypes,
                               Instant createdAt, Instant updatedAt) {
    }

    private static final String SELECT = """
            SELECT r.id, r.name, r.handling_mode, r.process_mode, r.auto_outcome, r.popup_enabled, r.notify_enabled,
                   r.sound_enabled, r.group_id, g.name AS group_name, r.priority, r.enabled, r.created_at, r.updated_at
            FROM dbo.alarm_rules r
            LEFT JOIN dbo.device_groups g ON g.id = r.group_id
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService audit;

    public AlarmRuleService(NamedParameterJdbcTemplate jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public Page<AlarmRuleDto> list(long tenantId, Boolean enabled, String handlingMode, int pageNumber, int pageSize) {
        String where = """
                 WHERE (:tenantId = 0 OR r.tenant_id = :tenantId) AND (:enabled IS NULL OR r.enabled = :enabled)
                   AND (:mode IS NULL OR r.handling_mode = :mode)
                """;
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("enabled", enabled, Types.BIT).addValue("mode", handlingMode, Types.VARCHAR)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.alarm_rules r" + where, p, Long.class);
        List<Map<String, Object>> rows = jdbc.queryForList(SELECT + where
                + " ORDER BY r.priority, r.name OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p);
        Map<Long, List<AlarmTypeRef>> types = types(tenantId, rows.stream().map(r -> Rows.id(r, "id")).toList());
        List<AlarmRuleDto> list = rows.stream().map(r -> dto(r, types.getOrDefault(Rows.id(r, "id"), List.of()))).toList();
        return PageRequests.page(list, pageNumber, pageSize, total == null ? 0 : total);
    }

    @Transactional(readOnly = true)
    public AlarmRuleDto get(long tenantId, long id) {
        Map<String, Object> row = jdbc.queryForList(SELECT + " WHERE (:tenantId = 0 OR r.tenant_id = :tenantId) AND r.id = :id",
                Map.of("tenantId", tenantId, "id", id)).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Alarm rule"));
        return dto(row, types(tenantId, List.of(id)).getOrDefault(id, List.of()));
    }

    @Transactional
    public AlarmRuleDto create(AuthPrincipal actor, AlarmRuleRequest req) {
        long tenantId = actor.tenantId();
        Set<Integer> typeIds = validate(tenantId, req);
        Long id = jdbc.queryForObject("""
                INSERT INTO dbo.alarm_rules (tenant_id, name, handling_mode, process_mode, auto_outcome, popup_enabled,
                                             notify_enabled, sound_enabled, group_id, priority, enabled)
                OUTPUT inserted.id
                VALUES (:tenantId, :name, :mode, :processMode, :autoOutcome, :popup, :notify, :sound, :groupId, :priority, :enabled)
                """, values(tenantId, req), Long.class);
        replaceTypes(id, typeIds);
        audit.record(tenantId, actor.userId(), "ALARM_RULE_CREATE", "ALARM_RULE", id, null, summary(req));
        return get(tenantId, id);
    }

    @Transactional
    public AlarmRuleDto update(AuthPrincipal actor, long id, AlarmRuleRequest req) {
        long tenantId = actor.tenantId();
        AlarmRuleDto before = get(tenantId, id);
        Set<Integer> typeIds = validate(tenantId, req);
        jdbc.update("""
                UPDATE dbo.alarm_rules SET name = :name, handling_mode = :mode, process_mode = :processMode,
                       auto_outcome = :autoOutcome, popup_enabled = :popup, notify_enabled = :notify, sound_enabled = :sound,
                       group_id = :groupId, priority = :priority, enabled = :enabled, updated_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id
                """, values(tenantId, req).addValue("id", id).addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
        replaceTypes(id, typeIds);
        audit.record(tenantId, actor.userId(), "ALARM_RULE_UPDATE", "ALARM_RULE", id,
                Map.of("name", before.name(), "handlingMode", before.handlingMode()), summary(req));
        return get(tenantId, id);
    }

    /** Physical delete; alarm_rule_types cascades. Alarms keep their rule_id (no FK). */
    @Transactional
    public void delete(AuthPrincipal actor, long id) {
        long tenantId = actor.tenantId();
        AlarmRuleDto before = get(tenantId, id);
        jdbc.update("DELETE FROM dbo.alarm_rules WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id", Map.of("tenantId", tenantId, "id", id));
        audit.record(tenantId, actor.userId(), "ALARM_RULE_DELETE", "ALARM_RULE", id,
                Map.of("name", before.name(), "handlingMode", before.handlingMode()), null);
    }

    private Set<Integer> validate(long tenantId, AlarmRuleRequest req) {
        boolean process = "PROCESS".equals(req.handlingMode());
        if (process && req.processMode() == null) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "processMode is required when handlingMode is PROCESS");
        }
        if (!process && req.processMode() != null) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "processMode is allowed only when handlingMode is PROCESS");
        }
        if (req.autoOutcome() != null && !"AUTO".equals(req.processMode())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "autoOutcome is allowed only when processMode is AUTO");
        }
        if (req.groupId() != null) {
            Integer found = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM dbo.device_groups WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND deleted_at IS NULL
                    """, Map.of("tenantId", tenantId, "id", req.groupId()), Integer.class);
            if (found == null || found == 0) {
                throw new ApiException(ErrorCode.INVALID_REFERENCE, "groupId does not exist");
            }
        }
        Set<Integer> ids = new LinkedHashSet<>(req.alarmTypeIds());
        if (ids.contains(null)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "alarmTypeIds must not contain null");
        }
        Integer found = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.alarm_types WHERE id IN (:ids)",
                Map.of("ids", ids), Integer.class);
        if (found == null || found != ids.size()) {
            throw new ApiException(ErrorCode.INVALID_REFERENCE, "Some alarmTypeIds do not exist");
        }
        return ids;
    }

    private void replaceTypes(long ruleId, Set<Integer> typeIds) {
        jdbc.update("DELETE FROM dbo.alarm_rule_types WHERE rule_id = :id", Map.of("id", ruleId));
        for (Integer typeId : typeIds) {
            jdbc.update("INSERT INTO dbo.alarm_rule_types (rule_id, alarm_type_id) VALUES (:id, :typeId)",
                    Map.of("id", ruleId, "typeId", typeId));
        }
    }

    private Map<Long, List<AlarmTypeRef>> types(long tenantId, List<Long> ruleIds) {
        Map<Long, List<AlarmTypeRef>> result = new LinkedHashMap<>();
        if (ruleIds.isEmpty()) {
            return result;
        }
        jdbc.queryForList("""
                SELECT rt.rule_id, t.id, t.label, t.category FROM dbo.alarm_rule_types rt
                JOIN dbo.alarm_rules r ON r.id = rt.rule_id AND (:tenantId = 0 OR r.tenant_id = :tenantId)
                JOIN dbo.alarm_types t ON t.id = rt.alarm_type_id
                WHERE rt.rule_id IN (:ids) ORDER BY t.label
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("ids", ruleIds))
                .forEach(r -> result.computeIfAbsent(Rows.id(r, "rule_id"), k -> new ArrayList<>())
                        .add(new AlarmTypeRef(Rows.count(r, "id"), Rows.str(r, "label"), Rows.small(r, "category"))));
        return result;
    }

    private static MapSqlParameterSource values(long tenantId, AlarmRuleRequest req) {
        return new MapSqlParameterSource("tenantId", tenantId)
                .addValue("name", req.name().trim(), Types.VARCHAR).addValue("mode", req.handlingMode(), Types.VARCHAR)
                .addValue("processMode", req.processMode(), Types.VARCHAR)
                .addValue("autoOutcome", req.autoOutcome(), Types.VARCHAR)
                .addValue("popup", req.popupEnabled() == null || req.popupEnabled(), Types.BIT)
                .addValue("notify", req.notifyEnabled() == null || req.notifyEnabled(), Types.BIT)
                .addValue("sound", req.soundEnabled() == null || req.soundEnabled(), Types.BIT)
                .addValue("groupId", req.groupId(), Types.BIGINT)
                .addValue("priority", req.priority() == null ? 100 : req.priority(), Types.SMALLINT)
                .addValue("enabled", req.enabled() == null || req.enabled(), Types.BIT);
    }

    private static Map<String, Object> summary(AlarmRuleRequest req) {
        return Map.of("name", req.name(), "handlingMode", req.handlingMode(), "alarmTypeIds", req.alarmTypeIds());
    }

    private static AlarmRuleDto dto(Map<String, Object> r, List<AlarmTypeRef> types) {
        return new AlarmRuleDto(Rows.id(r, "id"), Rows.str(r, "name"), Rows.str(r, "handling_mode"),
                Rows.str(r, "process_mode"), Rows.str(r, "auto_outcome"), Rows.bool(r, "popup_enabled"),
                Rows.bool(r, "notify_enabled"), Rows.bool(r, "sound_enabled"), Rows.lng(r, "group_id"),
                Rows.str(r, "group_name"), Rows.count(r, "priority"), Rows.bool(r, "enabled"), types,
                Rows.instant(r, "created_at"), Rows.instant(r, "updated_at"));
    }
}
