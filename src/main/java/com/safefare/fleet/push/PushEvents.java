package com.safefare.fleet.push;

import java.util.List;

/**
 * Application events that trigger pushes. They are published inside the transaction that stores the alarm or
 * notification and handled by {@link PushDispatcher} after it commits, on a background thread.
 */
public final class PushEvents {

    private PushEvents() {
    }

    /**
     * New alarms (dbo.alarms ids) of one tenant, pushed to the SafeFare Admin app of {@code recipientUserIds}
     * (users of that tenant).
     */
    public record AlertsCreated(long tenantId, List<Long> alarmIds, List<Long> recipientUserIds) {

        public AlertsCreated {
            alarmIds = List.copyOf(alarmIds);
            recipientUserIds = List.copyOf(recipientUserIds);
        }
    }

    /** A new in-app notification (dbo.notifications), pushed to the SafeFare Driver app of its user. */
    public record NotificationCreated(long tenantId, long userId, long notificationId, String type, int severity,
                                      String title, String body, String refType, String refId) {
    }
}
