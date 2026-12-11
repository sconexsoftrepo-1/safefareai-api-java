package com.safefare.fleet.reference;

/**
 * Display names of the alarm / notification severity scale stored in dbo.alarm_types.default_severity,
 * dbo.alarms.severity and dbo.notifications.severity: 1 severe, 2 moderate, 3 general, 4 notice.
 * Severity 1 is shown as CRITICAL.
 */
public final class Severity {

    public static final String CRITICAL = "CRITICAL";
    public static final String MODERATE = "MODERATE";
    public static final String GENERAL = "GENERAL";
    public static final String NOTICE = "NOTICE";

    private Severity() {
    }

    /** @return CRITICAL, MODERATE, GENERAL or NOTICE; null when the severity is null or outside 1-4 */
    public static String name(Number severity) {
        if (severity == null) {
            return null;
        }
        return switch (severity.intValue()) {
            case 1 -> CRITICAL;
            case 2 -> MODERATE;
            case 3 -> GENERAL;
            case 4 -> NOTICE;
            default -> null;
        };
    }
}
