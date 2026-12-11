package com.safefare.fleet.notification;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.push.PushEvents;
import com.safefare.fleet.reference.Severity;
import com.safefare.fleet.security.AuthPrincipal;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Types;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * In-app notifications (dbo.notifications, channel INAPP). Every user sees only their own notifications.
 * Other features call {@link #notify} inside their own transaction.
 */
@Service
public class NotificationService {

    /** Routine vendor alarms and alert assignments: the "Alarm" tab of the notification panel. */
    public static final String TYPE_ALARM = "ALARM";
    /** AI alarms (video, ADAS, DSM, BSD): the "AI Events" tab of the notification panel. */
    public static final String TYPE_AI_EVENT = "AI_EVENT";
    public static final String TYPE_DISPATCH = "DISPATCH";
    public static final String TYPE_LEAVE = "LEAVE";
    public static final String TYPE_SWAP = "SWAP";
    public static final String TYPE_SHIFT = "SHIFT";
    public static final String TYPE_SENSOR = "SENSOR";

    public record NotificationDto(long id, @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"ALARM", "AI_EVENT", "GEOFENCE", "DISPATCH", "LEAVE", "SWAP", "SHIFT", "EXPIRY", "MAINTENANCE", "COMMAND", "SENSOR", "SYSTEM"}) String type, short severity,
                                  @io.swagger.v3.oas.annotations.media.Schema(description = "Name of severity: 1 CRITICAL, 2 MODERATE, 3 GENERAL, 4 NOTICE",
                                          allowableValues = {"CRITICAL", "MODERATE", "GENERAL", "NOTICE"}) String severityName,
                                  String title, String body, String refType,
                                  String refId, Instant createdAt, Instant readAt, boolean read,
                                  @io.swagger.v3.oas.annotations.media.Schema(description = "Structured details (JSON object), e.g. previous and new sensor values; null when the notification has none") JsonNode details) {

        /** severityName is derived from severity. */
        public NotificationDto(long id, String type, short severity, String title, String body, String refType,
                               String refId, Instant createdAt, Instant readAt, boolean read, JsonNode details) {
            this(id, type, severity, Severity.name(severity), title, body, refType, refId, createdAt, readAt, read, details);
        }
    }

    /**
     * One tab of the notification panel: its unread count and newest unread notifications. {@code unreadBySeverity}
     * splits {@code unread} by severity name (CRITICAL, MODERATE, GENERAL, NOTICE; always all four keys).
     */
    public record NotificationTab(String type, long unread,
                                  @io.swagger.v3.oas.annotations.media.Schema(description = "Unread count per severity name: CRITICAL, MODERATE, GENERAL, NOTICE")
                                  Map<String, Long> unreadBySeverity,
                                  List<NotificationDto> items) {
    }

    /**
     * What the notification panel shows. {@code unreadTotal} counts every type, also those without a tab;
     * {@code unreadBySeverity} splits it by severity name (always all four keys).
     */
    public record NotificationPoll(long unreadTotal,
                                   @io.swagger.v3.oas.annotations.media.Schema(description = "Unread count of every type per severity name: CRITICAL, MODERATE, GENERAL, NOTICE")
                                   Map<String, Long> unreadBySeverity,
                                   NotificationTab aiEvents, NotificationTab alarm) {
    }

    /**
     * Types never pushed to the Driver app: alarms are pushed to the Admin app as alerts (AlarmNotifier), and alarm,
     * AI event and sensor notifications go to administrators, often in bursts.
     */
    private static final Set<String> NOT_PUSHED = Set.of(TYPE_ALARM, TYPE_AI_EVENT, TYPE_SENSOR);

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;

    public NotificationService(NamedParameterJdbcTemplate jdbc, ObjectMapper json, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.json = json;
        this.events = events;
    }

    /**
     * Severity 1 severe .. 4 notice (same scale as alarms). Only users of {@code tenantId} are notified: a
     * recipient from outside the tenant (the Safe-Fare Admin, who has no tenant, e.g. as the creator of a dispatch)
     * is skipped, since notifications are tenant inbox rows keyed by (tenant_id, user_id).
     */
    public void notify(long tenantId, Long userId, String type, int severity, String title, String body,
                       String refType, Object refId) {
        notify(tenantId, userId, type, severity, title, body, refType, refId, null);
    }

    /** As above, with structured details stored in dbo.notifications.payload and returned as {@code details}. */
    public void notify(long tenantId, Long userId, String type, int severity, String title, String body,
                       String refType, Object refId, Object details) {
        if (userId == null) {
            return;
        }
        String payload;
        try {
            payload = details == null ? "[]" : json.writeValueAsString(details);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Notification details are not serializable", e);
        }
        Instant now = Times.now();
        List<Long> ids = jdbc.queryForList("""
                INSERT INTO dbo.notifications (tenant_id, user_id, type, severity, title, body, payload, ref_type, ref_id,
                                               channel, delivery, created_at, sent_at)
                OUTPUT INSERTED.id
                SELECT :tenantId, :userId, :type, :severity, :title, :body, :payload, :refType, :refId, 'INAPP', 'SENT', :now, :now
                 WHERE EXISTS (SELECT 1 FROM dbo.users WHERE id = :userId AND tenant_id = :tenantId)
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("userId", userId)
                .addValue("payload", payload, Types.NVARCHAR)
                .addValue("type", type, Types.VARCHAR).addValue("severity", (short) severity, Types.SMALLINT)
                .addValue("title", Rows.truncate(title, 200), Types.VARCHAR)
                .addValue("body", Rows.truncate(body, 1000), Types.VARCHAR)
                .addValue("refType", refType, Types.VARCHAR)
                .addValue("refId", refId == null ? null : refId.toString(), Types.VARCHAR)
                .addValue("now", Times.utc(now), Types.TIMESTAMP), Long.class);
        if (!ids.isEmpty() && !NOT_PUSHED.contains(type)) {
            // Pushed to the user's SafeFare Driver app after this transaction commits.
            events.publishEvent(new PushEvents.NotificationCreated(tenantId, userId, ids.get(0), type, severity,
                    Rows.truncate(title, 200), Rows.truncate(body, 1000), refType, refId == null ? null : refId.toString()));
        }
    }

    /** Active users of the tenant with one of the role codes. */
    public List<Long> usersWithRoles(long tenantId, List<String> roles) {
        if (roles.isEmpty()) {
            return List.of();
        }
        return jdbc.queryForList("""
                SELECT u.id FROM dbo.users u JOIN dbo.roles r ON r.role_id = u.role_id
                WHERE u.tenant_id = :tenantId AND u.deleted_at IS NULL AND u.status = 'ACTIVE' AND r.code IN (:roles)
                ORDER BY u.id""",
                new MapSqlParameterSource("tenantId", tenantId).addValue("roles", roles), Long.class);
    }

    /** The notification panel, called every few seconds: tabs without unread notifications run no list query. */
    @Transactional(readOnly = true)
    public NotificationPoll poll(AuthPrincipal me, int limit) {
        Map<String, Long> unread = new HashMap<>();
        Map<String, Map<String, Long>> unreadBySeverity = new HashMap<>();
        Map<String, Long> allBySeverity = emptySeverityCounts();
        jdbc.queryForList("""
                SELECT type, severity, COUNT(*) AS unread FROM dbo.notifications
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND user_id = :userId AND read_at IS NULL
                GROUP BY type, severity
                """, Map.of("tenantId", me.tenantId(), "userId", me.userId()))
                .forEach(r -> {
                    String type = Rows.str(r, "type");
                    long n = ((Number) r.get("unread")).longValue();
                    unread.merge(type, n, Long::sum);
                    String name = Severity.name((Number) r.get("severity"));
                    if (name != null) {
                        unreadBySeverity.computeIfAbsent(type, t -> emptySeverityCounts()).merge(name, n, Long::sum);
                        allBySeverity.merge(name, n, Long::sum);
                    }
                });
        long total = unread.values().stream().mapToLong(Long::longValue).sum();
        return new NotificationPoll(total, allBySeverity, tab(me, TYPE_AI_EVENT, unread, unreadBySeverity, limit),
                tab(me, TYPE_ALARM, unread, unreadBySeverity, limit));
    }

    private NotificationTab tab(AuthPrincipal me, String type, Map<String, Long> unread,
                                Map<String, Map<String, Long>> unreadBySeverity, int limit) {
        long count = unread.getOrDefault(type, 0L);
        return new NotificationTab(type, count, unreadBySeverity.getOrDefault(type, emptySeverityCounts()),
                count == 0 ? List.of() : list(me, true, type, 1, limit).getContent());
    }

    /** CRITICAL, MODERATE, GENERAL, NOTICE (in that order) with count 0. */
    private static Map<String, Long> emptySeverityCounts() {
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put(Severity.CRITICAL, 0L);
        counts.put(Severity.MODERATE, 0L);
        counts.put(Severity.GENERAL, 0L);
        counts.put(Severity.NOTICE, 0L);
        return counts;
    }

    @Transactional(readOnly = true)
    public Page<NotificationDto> list(AuthPrincipal me, boolean unreadOnly, String type, int pageNumber, int pageSize) {
        MapSqlParameterSource p = new MapSqlParameterSource("tenantId", me.tenantId()).addValue("userId", me.userId())
                .addValue("unread", unreadOnly, Types.BIT).addValue("type", Rows.trimToNull(type), Types.VARCHAR)
                .addValue("offset", PageRequests.offset(pageNumber, pageSize)).addValue("size", pageSize);
        String where = """
                 FROM dbo.notifications WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND user_id = :userId
                  AND (:unread = 0 OR read_at IS NULL) AND (:type IS NULL OR type = :type)
                """;
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + where, p, Long.class);
        List<NotificationDto> rows = jdbc.queryForList("""
                SELECT id, type, severity, title, body, payload, ref_type, ref_id, created_at, read_at""" + where + """
                 ORDER BY created_at DESC, id DESC OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY
                """, p).stream().map(this::dto).toList();
        return PageRequests.page(rows, pageNumber, pageSize, total == null ? 0 : total);
    }

    @Transactional(readOnly = true)
    public long unreadCount(AuthPrincipal me) {
        Long n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM dbo.notifications WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND user_id = :userId AND read_at IS NULL
                """, Map.of("tenantId", me.tenantId(), "userId", me.userId()), Long.class);
        return n == null ? 0 : n;
    }

    @Transactional
    public NotificationDto setRead(AuthPrincipal me, long id, boolean read) {
        int n = jdbc.update("""
                UPDATE dbo.notifications SET read_at = CASE WHEN :read = 1 THEN COALESCE(read_at, :now) ELSE NULL END
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND user_id = :userId AND id = :id
                """, new MapSqlParameterSource("tenantId", me.tenantId()).addValue("userId", me.userId()).addValue("id", id)
                .addValue("read", read, Types.BIT).addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
        if (n == 0) {
            throw ApiException.notFound("Notification");
        }
        return dto(jdbc.queryForMap("""
                SELECT id, type, severity, title, body, payload, ref_type, ref_id, created_at, read_at
                FROM dbo.notifications WHERE id = :id
                """, Map.of("id", id)));
    }

    /** Marks the caller's notifications of {@code type} as read (all types when null); returns how many changed. */
    @Transactional
    public int markAllRead(AuthPrincipal me, String type) {
        return jdbc.update("""
                UPDATE dbo.notifications SET read_at = :now
                WHERE (:tenantId = 0 OR tenant_id = :tenantId) AND user_id = :userId AND read_at IS NULL
                  AND (:type IS NULL OR type = :type)
                """, new MapSqlParameterSource("tenantId", me.tenantId()).addValue("userId", me.userId())
                .addValue("type", Rows.trimToNull(type), Types.VARCHAR)
                .addValue("now", Times.utc(Times.now()), Types.TIMESTAMP));
    }

    private NotificationDto dto(Map<String, Object> r) {
        Instant readAt = Rows.instant(r, "read_at");
        return new NotificationDto(Rows.id(r, "id"), Rows.str(r, "type"), Rows.small(r, "severity"), Rows.str(r, "title"),
                Rows.str(r, "body"), Rows.str(r, "ref_type"), Rows.str(r, "ref_id"), Rows.instant(r, "created_at"),
                readAt, readAt != null, details(Rows.str(r, "payload")));
    }

    /** The stored payload as a JSON object; null for the empty default ("[]") or anything that is not an object. */
    private JsonNode details(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            JsonNode node = json.readTree(payload);
            return node != null && node.isObject() ? node : null;
        } catch (JsonProcessingException e) {
            return null;
        }
    }
}
