package com.safefare.fleet.alert;

import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.reference.Severity;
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
                           short severity,
                           @io.swagger.v3.oas.annotations.media.Schema(description = "Name of severity: 1 CRITICAL, 2 MODERATE, 3 GENERAL, 4 NOTICE",
                                   allowableValues = {"CRITICAL", "MODERATE", "GENERAL", "NOTICE"}) String severityName,
                           Float speedKmh, Double lat, Double lon, String address, Integer durationSeconds,
                           String mediaStatus, @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"NEW", "ACKNOWLEDGED", "IN_PROGRESS", "RESOLVED", "DISMISSED"}) String handlingStatus, String handlingOutcome, Long handledBy,
                           Instant handledAt, Long driverId, String driverName, Long assigneeUserId, String assigneeName) {

        /** severityName is derived from severity. */
        public AlertRow(long id, String vendorAlarmId, Instant alarmTime, Instant endedAt, long deviceId,
                        String deviceName, String terminalNo, int alarmTypeId, String alarmName, String kind,
                        short severity, Float speedKmh, Double lat, Double lon, String address, Integer durationSeconds,
                        String mediaStatus, String handlingStatus, String handlingOutcome, Long handledBy,
                        Instant handledAt, Long driverId, String driverName, Long assigneeUserId, String assigneeName) {
            this(id, vendorAlarmId, alarmTime, endedAt, deviceId, deviceName, terminalNo, alarmTypeId, alarmName, kind,
                    severity, Severity.name(severity), speedKmh, lat, lon, address, durationSeconds, mediaStatus,
                    handlingStatus, handlingOutcome, handledBy, handledAt, driverId, driverName, assigneeUserId, assigneeName);
        }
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
        MapSqlParameterSource p = filterParams(tenantId, q)
                .addValue("offset", PageRequests.offset(q.pageNumber(), q.pageSize())).addValue("size", q.pageSize());
        String where = filterWhere(safetyOnly);
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + where, p, Long.class);
        List<AlertRow> rows = jdbc.queryForList(SELECT + where
                + " ORDER BY a.alarm_time DESC, a.id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY", p)
                .stream().map(AlertRepository::row).toList();
        return PageRequests.page(rows, q.pageNumber(), q.pageSize(), total == null ? 0 : total);
    }

    private static MapSqlParameterSource filterParams(long tenantId, Query q) {
        return new MapSqlParameterSource("tenantId", tenantId)
                .addValue("from", Times.utc(q.from()), Types.TIMESTAMP).addValue("to", Times.utc(q.to()), Types.TIMESTAMP)
                .addValue("statusAll", isEmpty(q.statuses()), Types.BIT).addValue("statuses", orDummy(q.statuses(), ""))
                .addValue("severityAll", isEmpty(q.severities()), Types.BIT).addValue("severities", orDummy(q.severities(), (short) -1))
                .addValue("typeAll", isEmpty(q.alarmTypeIds()), Types.BIT).addValue("types", orDummy(q.alarmTypeIds(), -1))
                .addValue("deviceAll", isEmpty(q.deviceIds()), Types.BIT).addValue("devices", orDummy(q.deviceIds(), -1L))
                .addValue("driverId", q.driverId(), Types.BIGINT).addValue("assignee", q.assigneeUserId(), Types.BIGINT)
                .addValue("kind", q.kind(), Types.VARCHAR)
                .addValue("kw", q.keyword() == null ? null : "%" + q.keyword().toLowerCase() + "%", Types.VARCHAR);
    }

    /** FROM + WHERE of the alert filters (aliases of {@link AlertSql#FROM} and {@link AlertSql#ASSIGNEE}). */
    private static String filterWhere(boolean safetyOnly) {
        return AlertSql.FROM + AlertSql.ASSIGNEE + """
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
    }

    /** Number of alerts matching the filters for one severity and kind (AI / ROUTINE); open = not resolved or dismissed. */
    public record SeverityKindCount(short severity, String kind, int total, int open) {
    }

    /** Alerts matching the filters grouped by severity and kind (the severity and kind filters still apply). */
    public List<SeverityKindCount> countBySeverityAndKind(long tenantId, Query q) {
        return jdbc.queryForList("SELECT a.severity, CASE WHEN t.category = 3 THEN 'ROUTINE' ELSE 'AI' END AS kind,"
                + " COUNT(*) AS total, SUM(CASE WHEN a.handling_status IN " + AlertSql.OPEN_STATUSES
                + " THEN 1 ELSE 0 END) AS open_count" + filterWhere(false)
                + " GROUP BY a.severity, CASE WHEN t.category = 3 THEN 'ROUTINE' ELSE 'AI' END", filterParams(tenantId, q))
                .stream().map(r -> new SeverityKindCount(Rows.small(r, "severity"), Rows.str(r, "kind"),
                        Rows.count(r, "total"), Rows.count(r, "open_count"))).toList();
    }

    /** Driver poll counts for one severity and kind; maxId = highest alarm id among them. */
    public record DriverPollCount(short severity, String kind, int total, int open, long maxId) {
    }

    /**
     * Alarms attributed to the driver (alarms.driver_id, otherwise the driver assigned to the vehicle / device at the
     * alarm time) with alarm_time in [from, to) and id above {@code afterId} when given. Alias {@code a} etc.
     */
    private static final String DRIVER_POLL_WHERE = AlertSql.FROM + AlertSql.ASSIGNEE + """
             WHERE (:tenantId = 0 OR a.tenant_id = :tenantId) AND r.id = :driverId
               AND a.alarm_time >= :from AND a.alarm_time < :to
               AND (:afterId IS NULL OR a.id > :afterId)
               AND (:openOnly = 0 OR a.handling_status IN """ + AlertSql.OPEN_STATUSES + ")\n";

    private static MapSqlParameterSource driverPollParams(long tenantId, long driverId, Instant from, Instant to,
                                                          Long afterId, boolean openOnly) {
        return new MapSqlParameterSource("tenantId", tenantId).addValue("driverId", driverId)
                .addValue("from", Times.utc(from), Types.TIMESTAMP).addValue("to", Times.utc(to), Types.TIMESTAMP)
                .addValue("afterId", afterId, Types.BIGINT).addValue("openOnly", openOnly, Types.BIT);
    }

    /** Driver poll: the newest {@code limit} alarms of one kind (AI / ROUTINE), highest id first. */
    public List<AlertRow> driverPoll(long tenantId, long driverId, Instant from, Instant to, Long afterId,
                                     boolean openOnly, String kind, int limit) {
        return jdbc.queryForList(SELECT + DRIVER_POLL_WHERE + " AND" + AlertSql.KIND_FILTER
                        + " ORDER BY a.id DESC OFFSET 0 ROWS FETCH NEXT :limit ROWS ONLY",
                driverPollParams(tenantId, driverId, from, to, afterId, openOnly).addValue("kind", kind, Types.VARCHAR)
                        .addValue("limit", limit)).stream().map(AlertRepository::row).toList();
    }

    /** Highest id among the driver's alarms with alarm_time in [from, to), or null when none. */
    public Long driverMaxAlarmId(long tenantId, long driverId, Instant from, Instant to) {
        return jdbc.queryForObject("SELECT MAX(a.id)" + DRIVER_POLL_WHERE,
                driverPollParams(tenantId, driverId, from, to, null, false), Long.class);
    }

    /** Driver poll: counts per severity and kind, with the highest alarm id (the next poll cursor). */
    public List<DriverPollCount> driverPollCounts(long tenantId, long driverId, Instant from, Instant to, Long afterId,
                                                  boolean openOnly) {
        return jdbc.queryForList("SELECT a.severity, CASE WHEN t.category = 3 THEN 'ROUTINE' ELSE 'AI' END AS kind,"
                        + " COUNT(*) AS total, SUM(CASE WHEN a.handling_status IN " + AlertSql.OPEN_STATUSES
                        + " THEN 1 ELSE 0 END) AS open_count, MAX(a.id) AS max_id" + DRIVER_POLL_WHERE
                        + " GROUP BY a.severity, CASE WHEN t.category = 3 THEN 'ROUTINE' ELSE 'AI' END",
                driverPollParams(tenantId, driverId, from, to, afterId, openOnly))
                .stream().map(r -> new DriverPollCount(Rows.small(r, "severity"), Rows.str(r, "kind"),
                        Rows.count(r, "total"), Rows.count(r, "open_count"), Rows.id(r, "max_id"))).toList();
    }

    /** Detections of one alarm type for the alert filters; detections 0 for a type without any. */
    public record TypeDetections(int alarmTypeId, String code, String alarmName, String kind, short category,
                                 short defaultSeverity, int detections, int open, int resolved, int dismissed,
                                 int falsePositives, int severe, int vehicles, int drivers, Integer avgSpeedKmh,
                                 Instant firstDetectedAt, Instant lastDetectedAt) {
    }

    /**
     * Alerts matching the filters, grouped by alarm type, most detections first (ties: latest detection, then name).
     * includeZero adds the active alarm types without any detection (respecting the type and kind filters) at the end.
     */
    public List<TypeDetections> detectionsByType(long tenantId, Query q, boolean includeZero) {
        MapSqlParameterSource p = filterParams(tenantId, q).addValue("includeZero", includeZero, Types.BIT);
        return jdbc.queryForList("WITH agg AS (SELECT a.alarm_type_id, COUNT(*) AS detections,"
                + " SUM(CASE WHEN a.handling_status IN " + AlertSql.OPEN_STATUSES + " THEN 1 ELSE 0 END) AS open_count,"
                + """
                         SUM(CASE WHEN a.handling_status = 'RESOLVED' THEN 1 ELSE 0 END) AS resolved_count,
                         SUM(CASE WHEN a.handling_status = 'DISMISSED' THEN 1 ELSE 0 END) AS dismissed_count,
                         SUM(CASE WHEN a.handling_outcome = 'FALSE_POSITIVE' THEN 1 ELSE 0 END) AS false_positives,
                         SUM(CASE WHEN a.severity = 1 THEN 1 ELSE 0 END) AS severe_count,
                         COUNT(DISTINCT a.device_id) AS vehicles, COUNT(DISTINCT r.id) AS drivers,
                         CAST(ROUND(AVG(CAST(a.speed_kmh AS float)), 0) AS int) AS avg_speed,
                         MIN(a.alarm_time) AS first_at, MAX(a.alarm_time) AS last_at
                """ + filterWhere(false) + """
                 GROUP BY a.alarm_type_id)
                SELECT t.id, t.code, t.label, t.category, t.default_severity, COALESCE(g.detections, 0) AS detections,
                       COALESCE(g.open_count, 0) AS open_count, COALESCE(g.resolved_count, 0) AS resolved_count,
                       COALESCE(g.dismissed_count, 0) AS dismissed_count, COALESCE(g.false_positives, 0) AS false_positives,
                       COALESCE(g.severe_count, 0) AS severe_count, COALESCE(g.vehicles, 0) AS vehicles,
                       COALESCE(g.drivers, 0) AS drivers, g.avg_speed, g.first_at, g.last_at
                FROM dbo.alarm_types t
                LEFT JOIN agg g ON g.alarm_type_id = t.id
                WHERE g.alarm_type_id IS NOT NULL
                   OR (:includeZero = 1 AND t.is_active = 1 AND (:typeAll = 1 OR t.id IN (:types))
                       AND (:kind IS NULL OR (:kind = 'AI' AND t.category IN (1, 2, 4, 5)) OR (:kind = 'ROUTINE' AND t.category = 3)))
                ORDER BY COALESCE(g.detections, 0) DESC, g.last_at DESC, t.label, t.id
                """, p).stream().map(r -> {
            short category = Rows.small(r, "category");
            return new TypeDetections(Rows.integer(r, "id"), Rows.str(r, "code"), Rows.str(r, "label"),
                    AlertSql.kind(category), category, Rows.small(r, "default_severity"), Rows.count(r, "detections"),
                    Rows.count(r, "open_count"), Rows.count(r, "resolved_count"), Rows.count(r, "dismissed_count"),
                    Rows.count(r, "false_positives"), Rows.count(r, "severe_count"), Rows.count(r, "vehicles"),
                    Rows.count(r, "drivers"), Rows.integer(r, "avg_speed"), Rows.instant(r, "first_at"),
                    Rows.instant(r, "last_at"));
        }).toList();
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
