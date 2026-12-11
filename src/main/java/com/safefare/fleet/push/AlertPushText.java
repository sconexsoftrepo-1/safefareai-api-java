package com.safefare.fleet.push;

import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

/**
 * Title and body of an alert push, built on the server for iOS (Android apps build the same text from the data
 * payload). Same format as the mobile apps: title "Critical · Overspeed", body
 * "Speeding at 92 km/h • School Bus 12 · TS09 UB 4521 • Ravi Kumar".
 */
final class AlertPushText {

    private AlertPushText() {
    }

    static String title(Map<String, String> d) {
        String name = d.getOrDefault("alarmName", "Alert");
        String severity = d.get("severityName");
        if (severity == null) {
            return name;
        }
        return severity.charAt(0) + severity.substring(1).toLowerCase(Locale.ROOT) + " · " + name;
    }

    static String body(Map<String, String> d) {
        StringJoiner body = new StringJoiner(" • ");
        body.add(whatHappened(d));
        String vehicle = d.get("vehicleName");
        String number = d.getOrDefault("vehicleNumber", d.get("terminalNo"));
        if (vehicle != null && number != null && !number.equals(vehicle)) {
            body.add(vehicle + " · " + number);
        } else if (vehicle != null || number != null) {
            body.add(vehicle != null ? vehicle : number);
        }
        if (d.get("driverName") != null) {
            body.add(d.get("driverName"));
        }
        return body.toString();
    }

    /** The "what happened" line, from kind / alarmName (or "message" when present). */
    static String whatHappened(Map<String, String> d) {
        if (d.get("message") != null) {
            return d.get("message");
        }
        String name = d.getOrDefault("alarmName", "Alert");
        String k = (d.getOrDefault("kind", "") + " " + name).toLowerCase(Locale.ROOT);
        String speed = d.get("speedKmh");
        String atSpeed = speed == null ? "" : " at " + speed + " km/h";
        if (has(k, "sos", "panic", "emergency")) {
            return "Emergency (SOS) raised";
        }
        if (has(k, "collision", "crash", "accident")) {
            return "Possible collision detected" + atSpeed;
        }
        if (has(k, "overspeed", "speeding")) {
            String limit = d.get("speedLimit");
            return (speed == null ? "Speeding" : "Speeding at " + speed + " km/h")
                    + (limit == null ? "" : " (limit " + limit + " km/h)");
        }
        if (has(k, "harsh brak", "harsh accel", "harsh turn", "rapid accel", "sharp turn")) {
            return name + atSpeed;
        }
        if (has(k, "fatigue", "drows", "yawn", "tired")) {
            return "Driver fatigue detected";
        }
        if (has(k, "phone", "distract", "smok", "seatbelt", "seat belt")) {
            return "Driver distraction: " + name;
        }
        if (has(k, "geofence", "zone")) {
            String place = d.getOrDefault("geofenceName", "the zone");
            if (has(k, "exit", "leav", "left", " out")) {
                return "Left " + place;
            }
            if (has(k, "enter", "entr")) {
                return "Entered " + place;
            }
            return name;
        }
        if (has(k, "idle", "idling")) {
            String seconds = d.get("durationSeconds");
            return seconds == null ? "Vehicle idling"
                    : "Vehicle idling for " + Math.max(1, Math.round(Long.parseLong(seconds) / 60.0)) + " min";
        }
        if (has(k, "offline", "power", "tamper", "camera", "gps", "storage", "video loss", "disk")) {
            return "Device issue: " + name;
        }
        return name;
    }

    private static boolean has(String text, String... parts) {
        for (String p : parts) {
            if (text.contains(p)) {
                return true;
            }
        }
        return false;
    }
}
