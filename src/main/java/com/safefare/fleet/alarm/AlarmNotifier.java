package com.safefare.fleet.alarm;

import com.safefare.fleet.alarm.AlarmService.Kind;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.notification.NotificationService;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Notifies a tenant's configured roles (default ADMIN and FLEET OWNER) of alarms stored for the first time. AI alarms
 * become type AI_EVENT and routine alarms type ALARM, the two tabs of the notification panel.
 *
 * <p>Runs in the transaction that inserts the alarms, so an alarm and its notifications are committed together. Only
 * the first insert raises a notification: re-reading an alarm is an update, and if two readers race to insert the same
 * alarm, uq_alarms_vendor rolls one back along with its notifications.
 */
@Component
public class AlarmNotifier {

    /** An alarm inserted by the current vendor read. */
    public record NewAlarm(long alarmId, long deviceId, String deviceName, String terminalNo, int alarmTypeId,
                           String alarmName, Instant alarmTime, String vendorAlarmTime, int severity) {
    }

    private final NotificationService notifications;
    private final AlarmAlertProperties props;

    public AlarmNotifier(NotificationService notifications, AlarmAlertProperties props) {
        this.notifications = notifications;
        this.props = props;
    }

    /** @return number of notifications created */
    public int notifyNew(long tenantId, Kind kind, List<NewAlarm> created) {
        if (!props.enabled() || created.isEmpty()) {
            return 0;
        }
        Instant cutoff = Times.now().minus(props.maxAge());
        // Oldest first: the inbox sorts newest first by creation, so a batch must keep the alarm order.
        List<NewAlarm> recent = created.stream().filter(a -> !a.alarmTime().isBefore(cutoff))
                .sorted(Comparator.comparing(NewAlarm::alarmTime)).toList();
        if (recent.isEmpty()) {
            return 0;
        }
        List<Long> recipients = notifications.usersWithRoles(tenantId, props.roles());
        String type = kind == Kind.AI ? NotificationService.TYPE_AI_EVENT : NotificationService.TYPE_ALARM;
        int sent = 0;
        for (NewAlarm a : recent) {
            String title = a.deviceName() + ":" + a.alarmName();
            String body = a.deviceName() + " (" + a.terminalNo() + ") " + a.alarmName() + " at " + a.vendorAlarmTime();
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("kind", kind.name());
            details.put("alarmId", a.alarmId()); // GET /api/v1/alerts/{alarmId}
            details.put("deviceId", a.deviceId());
            details.put("deviceName", a.deviceName());
            details.put("terminalNo", a.terminalNo());
            details.put("alarmTypeId", a.alarmTypeId());
            details.put("alarmName", a.alarmName());
            details.put("alarmTime", a.alarmTime().toString());
            details.put("vendorAlarmTime", a.vendorAlarmTime());
            for (long userId : recipients) {
                notifications.notify(tenantId, userId, type, a.severity(), title, body, "ALARM", a.alarmId(), details);
                sent++;
            }
        }
        return sent;
    }
}
