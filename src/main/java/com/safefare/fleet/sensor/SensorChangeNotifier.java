package com.safefare.fleet.sensor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.notification.NotificationService;
import com.safefare.fleet.sensor.SensorRepository.DeviceRef;
import com.safefare.fleet.sensor.SensorRepository.Reading;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Sensor-change alerts. After an ingest, for every sensor of a bus that received new readings, the newest new reading
 * is compared with the sensor's last reading BEFORE this batch. When the value differs, each active user of the bus's
 * tenant with one of the configured roles (default ADMIN and FLEET OWNER) gets one in-app notification (type SENSOR)
 * with the previous and the new value, their times, and the changed fields of JSON values.
 *
 * <p>No alert: for the first reading of a sensor, for an unchanged value, for retries (nothing new stored), for
 * inactive readings, and for late data (the sensor already has a newer reading). Several readings of one sensor in a
 * batch give one alert (previous value before the batch -> newest value). Runs in the ingest transaction.
 */
@Component
public class SensorChangeNotifier {

    /** A reading stored by the current ingest. */
    public record NewReading(DeviceRef device, String sensorId, int sensorSubId, String data, Instant timestamp) {
    }

    /** One changed field of a JSON value. */
    public record FieldChange(String field, Object previous, Object current) {
    }

    private final SensorRepository sensors;
    private final NotificationService notifications;
    private final SensorAlertProperties props;
    private final ObjectMapper json;

    public SensorChangeNotifier(SensorRepository sensors, NotificationService notifications,
                                SensorAlertProperties props, ObjectMapper json) {
        this.sensors = sensors;
        this.notifications = notifications;
        this.props = props;
        this.json = json;
    }

    /** @return number of notifications created */
    public int notifyChanges(long tenantId, List<NewReading> created) {
        if (!props.enabled() || created.isEmpty() || props.roles().isEmpty()) {
            return 0;
        }
        Map<String, List<NewReading>> bySensor = new LinkedHashMap<>();
        for (NewReading r : created) {
            if (props.sensorTypes().contains(r.sensorSubId())) {
                bySensor.computeIfAbsent(r.device().id() + "|" + r.sensorId(), k -> new ArrayList<>()).add(r);
            }
        }
        if (bySensor.isEmpty()) {
            return 0;
        }
        List<Long> recipients = null;
        Map<Integer, String> typeNames = new LinkedHashMap<>();
        sensors.types().forEach(t -> typeNames.put(t.sensorSubId(), t.sensorName()));
        int sent = 0;
        for (List<NewReading> readings : bySensor.values()) {
            NewReading first = readings.get(0);
            NewReading newest = first;
            for (NewReading r : readings) {
                first = r.timestamp().isBefore(first.timestamp()) ? r : first;
                newest = r.timestamp().isAfter(newest.timestamp()) ? r : newest;
            }
            long deviceId = newest.device().id();
            if (sensors.hasLaterReading(deviceId, newest.sensorId(), newest.timestamp())) {
                continue; // late data: the sensor's current value did not change
            }
            Reading previous = sensors.previous(deviceId, newest.sensorId(), first.timestamp()).orElse(null);
            if (previous == null || previous.sensorData().equals(newest.data())) {
                continue; // first reading, or unchanged
            }
            if (recipients == null) {
                recipients = recipients(tenantId);
                if (recipients.isEmpty()) {
                    return 0;
                }
            }
            String typeName = typeNames.getOrDefault(newest.sensorSubId(), "Sensor " + newest.sensorSubId());
            List<FieldChange> changes = fieldChanges(previous.sensorData(), newest.data());
            DeviceRef d = newest.device();
            String title = typeName + " " + newest.sensorId() + " changed on " + d.name();
            String body = d.name() + " (" + d.terminalNo() + ") " + typeName + " " + newest.sensorId() + ": "
                    + previous.sensorData() + " -> " + newest.data() + " (" + previous.timestamp() + " -> "
                    + newest.timestamp() + ")" + describe(changes);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("kind", "SENSOR_CHANGE");
            details.put("deviceId", d.id());
            details.put("deviceName", d.name());
            details.put("terminalNo", d.terminalNo());
            details.put("sensorId", newest.sensorId());
            details.put("sensorSubId", newest.sensorSubId());
            details.put("sensorName", typeName);
            details.put("previousValue", previous.sensorData());
            details.put("previousTimestamp", previous.timestamp().toString());
            details.put("newValue", newest.data());
            details.put("newTimestamp", newest.timestamp().toString());
            details.put("changes", changes);
            int severity = severity(newest.sensorSubId(), newest.data());
            for (long userId : recipients) {
                notifications.notify(tenantId, userId, NotificationService.TYPE_SENSOR, severity, title, body,
                        "DEVICE", d.id(), details);
                sent++;
            }
        }
        return sent;
    }

    /** Active users of the tenant with one of the configured roles (none when alerts are disabled). */
    List<Long> recipients(long tenantId) {
        return props.enabled() ? notifications.usersWithRoles(tenantId, props.roles()) : List.of();
    }

    /** Field-by-field differences when both values are JSON objects; otherwise empty (the whole value changed). */
    List<FieldChange> fieldChanges(String previous, String current) {
        JsonNode a = object(previous);
        JsonNode b = object(current);
        List<FieldChange> out = new ArrayList<>();
        if (a == null || b == null) {
            return out;
        }
        Set<String> fields = new LinkedHashSet<>();
        a.fieldNames().forEachRemaining(fields::add);
        b.fieldNames().forEachRemaining(fields::add);
        for (String f : fields) {
            JsonNode x = a.get(f);
            JsonNode y = b.get(f);
            if (!Objects.equals(x, y)) {
                out.add(new FieldChange(f, value(x), value(y)));
            }
        }
        return out;
    }

    /** Smoke alarm 1 (severe), other smoke changes 3, everything else 4 (notice). */
    private int severity(int sensorSubId, String data) {
        if (sensorSubId != 1) {
            return 4;
        }
        JsonNode node = object(data);
        boolean alarm = data.toUpperCase().contains("SMOKE_DETECTED")
                || (node != null && node.path("alarm").asBoolean(false));
        return alarm ? 1 : 3;
    }

    private static String describe(List<FieldChange> changes) {
        if (changes.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(". Changed: ");
        for (Iterator<FieldChange> it = changes.iterator(); it.hasNext(); ) {
            FieldChange c = it.next();
            sb.append(c.field()).append(' ').append(c.previous()).append(" -> ").append(c.current());
            if (it.hasNext()) {
                sb.append(", ");
            }
        }
        return sb.toString();
    }

    private JsonNode object(String value) {
        String v = value == null ? "" : value.trim();
        if (!v.startsWith("{")) {
            return null;
        }
        try {
            JsonNode n = json.readTree(v);
            return n != null && n.isObject() ? n : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static Object value(JsonNode n) {
        if (n == null || n.isNull()) {
            return null;
        }
        if (n.isNumber()) {
            return n.numberValue();
        }
        if (n.isBoolean()) {
            return n.booleanValue();
        }
        return n.isTextual() ? n.textValue() : n.toString();
    }
}
