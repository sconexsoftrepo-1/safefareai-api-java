package com.safefare.fleet.push;

import com.safefare.fleet.alert.AlertRepository;
import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.push.PushEvents.AlertsCreated;
import com.safefare.fleet.push.PushEvents.NotificationCreated;
import com.safefare.fleet.push.PushTokenRepository.Target;
import com.safefare.fleet.reference.Severity;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Turns {@link PushEvents} into FCM pushes after the storing transaction commits, on a small background pool, so a
 * slow or failing push never delays or rolls back alarm ingestion or the request that created a notification.
 *
 * <ul>
 *   <li>Alerts (new alarms) go to the SafeFare Admin app (tokens with app ADMIN) of the recipients chosen by the
 *       publisher (the tenant's alarm-alert roles), with type "ALERT".</li>
 *   <li>Notifications go to the SafeFare Driver app (tokens with app DRIVER) of the notification's user, with type
 *       "NOTIFICATION".</li>
 * </ul>
 * All data values are strings; keys without a value are left out.
 */
@Component
public class PushDispatcher {

    private static final Logger log = LoggerFactory.getLogger(PushDispatcher.class);

    private final FcmSender sender;
    private final PushTokenRepository tokens;
    private final AlertRepository alerts;
    private final NamedParameterJdbcTemplate jdbc;
    private final PushProperties props;
    private final ThreadPoolExecutor executor;

    public PushDispatcher(FcmSender sender, PushTokenRepository tokens, AlertRepository alerts,
                          NamedParameterJdbcTemplate jdbc, PushProperties props) {
        this.sender = sender;
        this.tokens = tokens;
        this.alerts = alerts;
        this.jdbc = jdbc;
        this.props = props;
        AtomicInteger n = new AtomicInteger();
        this.executor = new ThreadPoolExecutor(props.threads(), props.threads(), 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(props.queueCapacity()), r -> {
                    Thread t = new Thread(r, "push-" + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }, (r, pool) -> log.warn("Push queue is full; a push was dropped"));
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        executor.shutdown();
        executor.awaitTermination(10, TimeUnit.SECONDS);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onAlertsCreated(AlertsCreated event) {
        if (sender.isEnabled() && !event.alarmIds().isEmpty() && !event.recipientUserIds().isEmpty()) {
            submit(() -> pushAlerts(event));
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onNotificationCreated(NotificationCreated event) {
        if (sender.isEnabled()) {
            submit(() -> pushNotification(event));
        }
    }

    private void submit(Runnable task) {
        executor.execute(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                log.warn("Push failed", e);
            }
        });
    }

    // ---- Alerts (SafeFare Admin) -------------------------------------------------------------------

    private void pushAlerts(AlertsCreated event) {
        List<Target> targets = tokens.targets(event.tenantId(), event.recipientUserIds(), PushTokenRepository.APP_ADMIN);
        if (targets.isEmpty()) {
            return;
        }
        for (long alarmId : event.alarmIds()) {
            AlertRow a = alerts.find(event.tenantId(), alarmId).orElse(null);
            if (a == null || a.severity() > props.alertMaxSeverityLevel()) {
                continue;
            }
            Map<String, String> data = alertData(a);
            sender.send("Alert " + alarmId, targets, data, AlertPushText.title(data), AlertPushText.body(data),
                    data.get("severityName"));
        }
    }

    private Map<String, String> alertData(AlertRow a) {
        Map<String, Object> extra = jdbc.queryForList("""
                SELECT t.code, v.vehicle_number FROM dbo.alarms al
                JOIN dbo.alarm_types t ON t.id = al.alarm_type_id
                JOIN dbo.devices d ON d.id = al.device_id
                LEFT JOIN dbo.vehicles v ON v.id = d.vehicle_id AND v.deleted_at IS NULL
                WHERE al.id = :id
                """, Map.of("id", a.id())).stream().findFirst().orElse(Map.of());
        Map<String, String> data = new LinkedHashMap<>();
        data.put("type", "ALERT");
        data.put("alertId", String.valueOf(a.id()));
        put(data, "severityName", a.severityName());
        put(data, "severity", a.severity());
        put(data, "alarmName", a.alarmName());
        put(data, "kind", Rows.str(extra, "code"));
        put(data, "vehicleName", a.deviceName());
        put(data, "vehicleNumber", Rows.str(extra, "vehicle_number"));
        put(data, "terminalNo", a.terminalNo());
        put(data, "driverName", a.driverName());
        put(data, "speedKmh", a.speedKmh() == null ? null : Math.round(a.speedKmh()));
        put(data, "address", Rows.truncate(a.address(), 300));
        put(data, "durationSeconds", a.durationSeconds());
        put(data, "alarmTime", a.alarmTime());
        data.put("route", "/alerts/" + a.id());
        return data;
    }

    // ---- Notifications (SafeFare Driver) -----------------------------------------------------------

    private void pushNotification(NotificationCreated n) {
        List<Target> targets = tokens.targets(n.tenantId(), List.of(n.userId()), PushTokenRepository.APP_DRIVER);
        if (targets.isEmpty()) {
            return;
        }
        Map<String, String> data = new LinkedHashMap<>();
        data.put("type", "NOTIFICATION");
        data.put("notificationId", String.valueOf(n.notificationId()));
        put(data, "title", n.title());
        put(data, "body", Rows.truncate(n.body(), 1000));
        put(data, "severityName", Severity.name(n.severity()));
        put(data, "severity", n.severity());
        put(data, "category", n.type());
        put(data, "refType", n.refType());
        put(data, "refId", n.refId());
        if ("ALARM".equals(n.refType())) {
            put(data, "safetyEventId", n.refId());
        }
        put(data, "alarmTime", Instant.now());
        sender.send("Notification " + n.notificationId(), targets, data, n.title(), n.body(), data.get("severityName"));
    }

    /** Adds a value as a string; null, blank and placeholder values ("-", "null", "unassigned") are left out. */
    static void put(Map<String, String> m, String key, Object value) {
        if (value == null) {
            return;
        }
        String s = String.valueOf(value).trim();
        String lower = s.toLowerCase(Locale.ROOT);
        if (s.isEmpty() || s.equals("-") || lower.equals("null") || lower.equals("n/a") || lower.equals("none")
                || lower.equals("unknown") || lower.equals("unassigned")) {
            return;
        }
        m.put(key, s);
    }
}
