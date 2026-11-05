package com.safefare.fleet.alert;

/**
 * Shared SQL for alarms read from local data. An alarm is attributed to {@code alarms.driver_id} when set, otherwise
 * to the driver assigned to the vehicle at the alarm time (dbo.device_driver_assignments). The assignee is the user
 * of the latest ASSIGN action.
 */
public final class AlertSql {

    /** Alias {@code a} = alarms, {@code d} = devices, {@code t} = alarm_types, {@code r} = attributed driver. */
    public static final String FROM = """
             FROM dbo.alarms a
             JOIN dbo.devices d ON d.id = a.device_id
             JOIN dbo.alarm_types t ON t.id = a.alarm_type_id
             OUTER APPLY (SELECT TOP 1 x.driver_id FROM dbo.device_driver_assignments x
                          WHERE x.tenant_id = a.tenant_id AND x.device_id = a.device_id AND x.assigned_from <= a.alarm_time
                            AND (x.assigned_to IS NULL OR x.assigned_to > a.alarm_time)
                          ORDER BY x.assigned_from DESC) ad
             LEFT JOIN dbo.drivers r ON r.id = COALESCE(a.driver_id, ad.driver_id)
            """;

    /** Adds alias {@code u} = current assignee (latest ASSIGN action). Append after {@link #FROM}. */
    public static final String ASSIGNEE = """
             OUTER APPLY (SELECT TOP 1 aa.assignee_user_id FROM dbo.alarm_actions aa
                          WHERE aa.alarm_id = a.id AND aa.alarm_time = a.alarm_time AND aa.action_type = 'ASSIGN'
                          ORDER BY aa.created_at DESC, aa.id DESC) asg
             LEFT JOIN dbo.users u ON u.id = asg.assignee_user_id
            """;

    /** AI categories: 1 video, 2 ADAS, 4 DSM, 5 BSD; ROUTINE: 3 general. */
    public static final String KIND_FILTER = """
             (:kind IS NULL OR (:kind = 'AI' AND t.category IN (1, 2, 4, 5)) OR (:kind = 'ROUTINE' AND t.category = 3))
            """;

    /** Open = not yet resolved or dismissed. */
    public static final String OPEN_STATUSES = "('NEW','ACKNOWLEDGED','IN_PROGRESS')";

    /**
     * Alarm type raised by the platform itself (not a vendor id): sensor-vs-BMS passenger count mismatch (migration
     * V20). Shown on the Alerts screen, but not a driving-safety event.
     */
    public static final int PASSENGER_COUNT_MISMATCH = 100001;

    /** Alarm types that are not driving-safety events: never counted in safety scores, analytics or trip alarms. */
    public static final String NON_SAFETY_TYPES = "(" + PASSENGER_COUNT_MISMATCH + ")";

    /** Safety events only (alias {@code a}). Starts with " AND". */
    public static final String SAFETY_ONLY = " AND a.alarm_type_id NOT IN " + NON_SAFETY_TYPES;

    /** Safety events only, for queries on dbo.alarms without an alias. Starts with " AND". */
    public static final String SAFETY_ONLY_UNALIASED = " AND alarm_type_id NOT IN " + NON_SAFETY_TYPES;

    /** Penalty points per alarm by severity (1 severe .. 4 notice), used by safety scores. */
    public static final String PENALTY = "CASE a.severity WHEN 1 THEN 10 WHEN 2 THEN 5 WHEN 3 THEN 2 ELSE 1 END";

    private AlertSql() {
    }

    public static String kind(short category) {
        return category == 3 ? "ROUTINE" : "AI";
    }
}
