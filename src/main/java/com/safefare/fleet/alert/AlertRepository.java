package com.safefare.fleet.alert;

import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.vendor.MediaUrls;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Local alarm records with their handling state (dbo.alarms), history (dbo.alarm_actions) and evidence (dbo.alarm_media). */
@Repository
public class AlertRepository {

    public record Query(Instant from, Instant to, List<String> statuses, List<Short> severities, List<Integer> alarmTypeIds,
                        List<Long> deviceIds, Long driverId, Long assigneeUserId, String kind, String keyword,
                        int pageNumber, int pageSize) {
    }

    public record AlertRow(long id, String vendorAlarmId, Instant alarmTime, Instant endedAt, long deviceId,
                           String deviceName, String terminalNo, int alarmTypeId, String alarmName, String kind,
                           short severity, Float speedKmh, Double lat, Double lon, String address, Integer durationSeconds,
                           String mediaStatus, @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"NEW", "ACKNOWLEDGED", "IN_PROGRESS", "RESOLVED", "DISMISSED"}) String handlingStatus, String handlingOutcome, Long handledBy,
                           Instant handledAt, Long driverId, String driverName, Long assigneeUserId, String assigneeName) {
    }

    public record ActionRow(long id, String actionType, Long actorUserId, String actorName, Long assigneeUserId,
                            String assigneeName, String note, boolean automatic, Instant createdAt, Short stepNo) {
    }

    public record EvidenceRow(long id, String mediaType, Short channel, String url, String status, String contentType,
                              Long sizeBytes, Integer durationMs, Instant storedAt, Instant createdAt) {
    }

    static final String SELECT = """
            SELECT a.id, a.vendor_alarm_id, a.alarm_time, a.ended_at, a.device_id, d.name AS device_name, d.terminal_no,
                   a.alarm_type_id, t.label AS alarm_name, t.category, a.severity, a.speed_kmh, a.lat, a.lon, a.address,
                   a.duration_seconds, a.media_status, a.handling_status, a.handling_outcome, a.handled_by, a.handled_at,
                   r.id AS driver_id, r.name AS driver_name, asg.assignee_user_id, u.display_name AS assignee_name
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final MediaUrls urls;

    public AlertRepository(NamedParameterJdbcTemplate jdbc, MediaUrls urls) {
        this.jdbc = jdbc;
        this.urls = urls;
    }

    /** Every alert, including platform-raised non-safety ones (Alerts screen). */
    public Page<AlertRow> search(long tenantId, Query q) {
        return search(tenantId, q, false);
    }

    /** Driving-safety events only: no platform-raised non-safety alerts such as passenger count mismatches. */
    public Page<AlertRow> searchSafety(long tenantId, Query q) {
        return search(tenantId, q, true);
    }

    private Page<AlertRow> search(long tenantId, Query q, boolean safetyOnly) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(q.from()), Types.TIMESTAMP).addValue("to", Times.utc(q.to()), Types.TIMESTAMP)
                .addValue("statusAll", isEmpty(q.statuses()), Types.BIT).addValue("statuses", orDummy(q.statuses(), ""))
                .addValue("severityAll", isEmpty(q.severities()), Types.BIT).addValue("severities", orDummy(q.severities(), (short) -1))
                .addValue("typeAll", isEmpty(q.alarmTypeIds()), Types.BIT).addValue("types", orDummy(q.alarmTypeIds(), -1))
                .addValue("deviceAll", isEmpty(q.deviceIds()), Types.BIT).addValue("devices", orDummy(q.deviceIds(), -1L))
                .addValue("driverId", q.driverId(), Types.BIGINT).addValue("assignee", q.assigneeUserId(), Types.BIGINT)
                .addValue("kind", q.kind(), Types.VARCHAR)
                .addValue("kw", q.keyword() == null ? null : "%" + q.keyword().toLowerCase() + "%", Types.VARCHAR)
                .addValue("offset", PageRequests.offset(q.pageNumber(), q.pageSize())).addValue("size", q.pageSize());
        String where = AlertSql.FROM + AlertSql.ASSIGNEE + """
                 WHERE (:tenantId = 0 OR a.tenant_id = :tenantId) AND a.alarm_time >= :from AND a.alarm_time < :to
                   AND (:statusAll = 1 OR a.handling_status IN (:statuses))
                   AND (:severityAll = 1 OR a.severity IN (:severities))
                   AND (:typeAll = 1 OR a.alarm_type_id IN (:types))
                   AND (:deviceAll = 1 OR a.device_id IN (:devices))
                   AND (:driverId IS NULL OR r.id = :driverId)
                   AND (:assignee IS NULL OR asg.assignee_user_id = :assignee)
                   AND (:kw IS NULL OR LOWER(d.name) LIKE :kw OR d.terminal_no LIKE :kw OR LOWER(t.label) LIKE :kw
                        OR LOWER(r.name) LIKE :kw OR a.vendor_alarm_id LIKE :kw)
                   AND""" + AlertSql.KIND_FILTER + (safetyOnly ? AlertSql.SAFETY_ONLY : "");
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + where, p, Long.class);
        List<AlertRow> rows = jdbc.queryForList(SELECT + where
                + " ORDER BY a.alarm_time DESC, a.id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(AlertRepository::row).toList();
        return PageRequests.page(rows, q.pageNumber(), q.pageSize(), total == null ? 0 : total);
    }

    public Optional<AlertRow> find(long tenantId, long id) {
        return jdbc.queryForList(SELECT + AlertSql.FROM + AlertSql.ASSIGNEE + " WHERE (:tenantId = 0 OR a.tenant_id = :tenantId) AND a.id = :id",
                Map.of("tenantId", tenantId, "id", id)).stream().map(AlertRepository::row).findFirst();
    }

    /** Alarms of one device in [from, to), oldest first (video timeline markers, trip routes). */
    public List<AlertRow> forDevice(long tenantId, long deviceId, Instant from, Instant to, int limit) {
        return jdbc.queryForList(SELECT + AlertSql.FROM + AlertSql.ASSIGNEE + """
                 WHERE (:tenantId = 0 OR a.tenant_id = :tenantId) AND a.device_id = :deviceId AND a.alarm_time >= :from AND a.alarm_time < :to
                 ORDER BY a.alarm_time OFFSET 0 ROWS FETCH NEXT :limit ROWS ONLY
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("deviceId", deviceId)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP)
                .addValue("limit", limit)).stream().map(AlertRepository::row).toList();
    }

    public List<ActionRow> actions(long tenantId, long alarmId) {
        return jdbc.queryForList("""
                SELECT x.id, x.action_type, x.actor_user_id, ua.display_name AS actor_name, x.assignee_user_id,
                       ub.display_name AS assignee_name, x.note, x.is_automatic, x.created_at, x.step_no
                FROM dbo.alarm_actions x
                LEFT JOIN dbo.users ua ON ua.id = x.actor_user_id
                LEFT JOIN dbo.users ub ON ub.id = x.assignee_user_id
                WHERE (:tenantId = 0 OR x.tenant_id = :tenantId) AND x.alarm_id = :id ORDER BY x.created_at, x.id
                """, Map.of("tenantId", tenantId, "id", alarmId)).stream().map(r -> new ActionRow(Rows.id(r, "id"),
                Rows.str(r, "action_type"), Rows.lng(r, "actor_user_id"), Rows.str(r, "actor_name"),
                Rows.lng(r, "assignee_user_id"), Rows.str(r, "assignee_name"), Rows.str(r, "note"),
                Boolean.TRUE.equals(Rows.bool(r, "is_automatic")), Rows.instant(r, "created_at"), Rows.small(r, "step_no"))).toList();
    }

    public List<EvidenceRow> evidence(long tenantId, Collection<Long> alarmIds) {
        if (alarmIds.isEmpty()) {
            return List.of();
        }
        return jdbc.queryForList("""
                SELECT id, alarm_id, media_type, channel, vendor_url, s3_key, status, content_type, size_bytes, duration_ms,
                       stored_at, created_at
                FROM dbo.alarm_media WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND alarm_id IN (:ids) ORDER BY alarm_id, media_type, id
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("ids", alarmIds))
                .stream().map(r -> new EvidenceRow(Rows.id(r, "id"), Rows.str(r, "media_type"), Rows.small(r, "channel"),
                        urls.resolve(Rows.str(r, "vendor_url")), Rows.str(r, "status"), Rows.str(r, "content_type"),
                        Rows.lng(r, "size_bytes"), Rows.integer(r, "duration_ms"), Rows.instant(r, "stored_at"),
                        Rows.instant(r, "created_at"))).toList();
    }

    /**
     * Moves the handling status when it is currently one of {@code fromStatuses}. Resolving / dismissing records the
     * handler; reopening clears handler and outcome. Returns false when the alarm was not in an allowed state.
     */
    public boolean transition(long tenantId, long id, Collection<String> fromStatuses, String toStatus, String outcome,
                              Long handledBy, boolean closing) {
        int n = jdbc.update("""
                UPDATE dbo.alarms SET handling_status = :to,
                       handling_outcome = CASE WHEN :closing = 1 THEN :outcome WHEN :to IN ('NEW','ACKNOWLEDGED','IN_PROGRESS')
                                               THEN NULL ELSE handling_outcome END,
                       handled_by = CASE WHEN :closing = 1 THEN :handledBy WHEN :to IN ('NEW','ACKNOWLEDGED','IN_PROGRESS')
                                         THEN NULL ELSE handled_by END,
                       handled_at = CASE WHEN :closing = 1 THEN :now WHEN :to IN ('NEW','ACKNOWLEDGED','IN_PROGRESS')
                                         THEN NULL ELSE handled_at END
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND id = :id AND handling_status IN (:from)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("id", id).addValue("from", fromStatuses)
                .addValue("to", toStatus, Types.VARCHAR).addValue("outcome", outcome, Types.VARCHAR)
                .addValue("handledBy", handledBy, Types.BIGINT).addValue("closing", closing, Types.BIT)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
        return n > 0;
    }

    public void addAction(long tenantId, long alarmId, Instant alarmTime, String actionType, Long actorUserId,
                          Long assigneeUserId, String note) {
        jdbc.update("""
                INSERT INTO dbo.alarm_actions (tenant_id, alarm_id, alarm_time, action_type, actor_user_id, assignee_user_id, note)
                VALUES (:tenantId, :alarmId, :alarmTime, :type, :actor, :assignee, :note)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("alarmId", alarmId)
                .addValue("alarmTime", Times.utc(alarmTime), Types.TIMESTAMP).addValue("type", actionType, Types.VARCHAR)
                .addValue("actor", actorUserId, Types.BIGINT).addValue("assignee", assigneeUserId, Types.BIGINT)
                .addValue("note", Rows.truncate(note, 1000), Types.VARCHAR));
    }

    /** Records one step of the high-priority 5-step closure. */
    public void addStep(long tenantId, long alarmId, Instant alarmTime, short stepNo, Long actorUserId, String note) {
        jdbc.update("""
                INSERT INTO dbo.alarm_actions (tenant_id, alarm_id, alarm_time, action_type, step_no, actor_user_id, note)
                VALUES (:tenantId, :alarmId, :alarmTime, 'HIGH_PRIORITY_STEP', :step, :actor, :note)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("alarmId", alarmId)
                .addValue("alarmTime", Times.utc(alarmTime), Types.TIMESTAMP).addValue("step", stepNo, Types.SMALLINT)
                .addValue("actor", actorUserId, Types.BIGINT).addValue("note", Rows.truncate(note, 1000), Types.VARCHAR));
    }

    /** Highest completed step of the 5-step closure (0 when none). */
    public int lastStep(long tenantId, long alarmId) {
        Integer n = jdbc.queryForObject("""
                SELECT COALESCE(MAX(step_no), 0) FROM dbo.alarm_actions
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND alarm_id = :id AND action_type = 'HIGH_PRIORITY_STEP'
                """, Map.of("tenantId", tenantId, "id", alarmId), Integer.class);
        return n == null ? 0 : n;
    }

    public static AlertRow row(Map<String, Object> r) {
        Short category = Rows.small(r, "category");
        return new AlertRow(Rows.id(r, "id"), Rows.str(r, "vendor_alarm_id"), Rows.instant(r, "alarm_time"),
                Rows.instant(r, "ended_at"), Rows.id(r, "device_id"), Rows.str(r, "device_name"), Rows.str(r, "terminal_no"),
                Rows.integer(r, "alarm_type_id"), Rows.str(r, "alarm_name"),
                category == null ? null : AlertSql.kind(category), Rows.small(r, "severity"), Rows.flt(r, "speed_kmh"),
                Rows.dbl(r, "lat"), Rows.dbl(r, "lon"), Rows.str(r, "address"), Rows.integer(r, "duration_seconds"),
                Rows.str(r, "media_status"), Rows.str(r, "handling_status"), Rows.str(r, "handling_outcome"),
                Rows.lng(r, "handled_by"), Rows.instant(r, "handled_at"), Rows.lng(r, "driver_id"),
                Rows.str(r, "driver_name"), Rows.lng(r, "assignee_user_id"), Rows.str(r, "assignee_name"));
    }

    private static boolean isEmpty(Collection<?> c) {
        return c == null || c.isEmpty();
    }

    private static <T> Collection<T> orDummy(Collection<T> c, T dummy) {
        return isEmpty(c) ? List.of(dummy) : c;
    }
}
