package com.safefare.fleet.sensor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.alert.AlertSql;
import com.safefare.fleet.notification.NotificationService;
import com.safefare.fleet.push.PushEvents;
import com.safefare.fleet.sensor.PassengerDtos.CapacityDto;
import com.safefare.fleet.sensor.PassengerDtos.PassengerSummaryDto;
import com.safefare.fleet.sensor.PassengerLedger.Row;
import com.safefare.fleet.sensor.PassengerRepository.Alert;
import com.safefare.fleet.sensor.SensorRepository.DeviceRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stop-wise BMS and sensor passenger counts ({@link PassengerLedger}), bus capacity monitoring and passenger alerts.
 *
 * <p>Counts are derived on every request from the stored visits, BMS rows and IR readings, which are never modified.
 * A late or retried reading is therefore reconciled automatically and can never be counted twice (readings are unique
 * per bus, sensor and timestamp). History before the requested window (up to {@code trip-lookback}) is read so that a
 * window starting mid-trip still carries the trip's counts forward.
 */
@Service
public class PassengerCountService {

    private static final Logger log = LoggerFactory.getLogger(PassengerCountService.class);
    /** Visits read per calculation, including the history before the window. */
    private static final int LOAD_LIMIT = 5000;

    public static final String ACTUAL_OVER_CAPACITY = "ACTUAL_OVER_CAPACITY";
    public static final String SENSOR_OVER_CAPACITY = "SENSOR_OVER_CAPACITY";
    public static final String SENSOR_MISMATCH = "SENSOR_MISMATCH";

    /** Computed rows of the window [from, to) (at most {@code limit}). */
    public record Ledger(int busCapacity, String capacitySource, int totalVisits, boolean truncated, List<Row> rows) {

        public CapacityDto capacity(Row r) {
            return new CapacityDto(busCapacity, capacitySource, r.actualOverCapacity(), r.sensorOverCapacity(),
                    r.actualOverCapacityBy(), r.sensorOverCapacityBy());
        }
    }

    /** Severity of a mismatch on the Alerts screen and in notifications (3 = general). */
    private static final int MISMATCH_SEVERITY = 3;

    private final PassengerRepository repo;
    private final PassengerCountProperties props;
    private final SensorChangeNotifier recipients;
    private final NotificationService notifications;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;

    public PassengerCountService(PassengerRepository repo, PassengerCountProperties props,
                                 SensorChangeNotifier recipients, NotificationService notifications, ObjectMapper json,
                                 ApplicationEventPublisher events) {
        this.events = events;
        this.repo = repo;
        this.props = props;
        this.recipients = recipients;
        this.notifications = notifications;
        this.json = json;
    }

    @Transactional(readOnly = true)
    public Ledger ledger(DeviceRef device, Instant from, Instant to, int limit) {
        Integer vehicleCapacity = repo.vehicleCapacity(device.id()).orElse(null);
        int capacity = vehicleCapacity != null ? vehicleCapacity : props.defaultBusCapacity();
        List<PassengerLedger.Visit> visits = repo.visits(device.tenantId(), device.id(), from.minus(props.tripLookback()),
                to, (int) props.lookback().toSeconds(), LOAD_LIMIT);
        List<Row> all = new PassengerLedger(capacity, props.tripGap(), props.mismatchAlertThreshold()).compute(visits);
        List<Row> inRange = new ArrayList<>();
        for (Row r : all) {
            if (!r.visit().stopVisitTime().isBefore(from) && inRange.size() < limit) {
                inRange.add(r);
            }
        }
        long total = repo.countVisits(device.id(), from, to);
        return new Ledger(capacity, vehicleCapacity != null ? PassengerDtos.CAPACITY_VEHICLE : PassengerDtos.CAPACITY_DEFAULT,
                (int) total, total > inRange.size(), inRange);
    }

    /**
     * Records the alerts of the stop visits in [from, to) and notifies the configured roles (default ADMIN and FLEET
     * OWNER). Every over-capacity visit is recorded (history); a notification is sent when a count first goes over
     * capacity in a trip and for every new sensor-vs-BMS discrepancy. Re-evaluating the same data records nothing new.
     *
     * @return alert rows recorded now
     */
    @Transactional
    public int evaluateAlerts(DeviceRef device, Instant from, Instant to) {
        Ledger ledger = ledger(device, from, to, LOAD_LIMIT);
        int created = 0;
        List<Long> users = null;
        for (Row r : ledger.rows()) {
            List<Object[]> flags = new ArrayList<>();
            if (r.actualOverCapacity()) {
                flags.add(new Object[] {ACTUAL_OVER_CAPACITY, r.actualCapacityAlert(), r.actualOverCapacityBy()});
            }
            if (r.sensorOverCapacity()) {
                flags.add(new Object[] {SENSOR_OVER_CAPACITY, r.sensorCapacityAlert(), r.sensorOverCapacityBy()});
            }
            if (r.mismatchAlert()) {
                flags.add(new Object[] {SENSOR_MISMATCH, true, null});
            }
            for (Object[] f : flags) {
                String type = (String) f[0];
                boolean inserted = repo.insertAlert(new Alert(device.tenantId(), device.id(), r.visit().stopId(), type,
                        r.visit().stopName(), r.visit().stopVisitTime(), r.busCapacity(), r.actualCount(),
                        r.sensorCount(), r.difference(), (Integer) f[2]));
                if (!inserted) {
                    continue;
                }
                created++;
                // A mismatch is also raised on the Alerts screen, where it can be acknowledged and resolved.
                Long alarmId = type.equals(SENSOR_MISMATCH) ? raiseMismatchAlarm(device, r) : null;
                if ((Boolean) f[1]) {
                    if (users == null) {
                        users = recipients.recipients(device.tenantId());
                    }
                    notify(device, r, type, users, alarmId);
                    repo.markNotified(r.visit().stopId(), type);
                }
            }
        }
        if (created > 0) {
            log.info("Passenger alerts recorded: tenant={} device={} alerts={}", device.tenantId(), device.id(), created);
        }
        return created;
    }

    @Transactional(readOnly = true)
    public PassengerSummaryDto summary(DeviceRef device, Instant from, Instant to, int limit) {
        Ledger ledger = ledger(device, from, to, limit);
        Row latestActual = null;
        Row latestSensor = null;
        Row latestCompared = null;
        int compared = 0;
        int matched = 0;
        int overCapacity = 0;
        int missingBms = 0;
        int missingSensor = 0;
        Integer maxActual = null;
        Integer maxSensor = null;
        Instant lastUpdated = null;
        for (Row r : ledger.rows()) {
            if (r.actualCount() != null) {
                latestActual = r;
                maxActual = maxActual == null ? r.actualCount() : Math.max(maxActual, r.actualCount());
            } else {
                missingBms++;
            }
            if (r.sensorCount() != null) {
                latestSensor = r;
                maxSensor = maxSensor == null ? r.sensorCount() : Math.max(maxSensor, r.sensorCount());
            } else {
                missingSensor++;
            }
            if (r.compared()) {
                latestCompared = r;
                compared++;
                if (r.difference() == 0) {
                    matched++;
                }
            }
            if (r.actualOverCapacity() || r.sensorOverCapacity()) {
                overCapacity++;
            }
            lastUpdated = latest(lastUpdated, r.visit().stopVisitTime());
            lastUpdated = latest(lastUpdated, r.visit().ir().lastReadingAt());
            lastUpdated = latest(lastUpdated, r.visit().bms() == null ? null : r.visit().bms().recordedAt());
        }
        int cap = ledger.busCapacity();
        Integer actual = latestActual == null ? null : latestActual.actualCount();
        Integer sensor = latestSensor == null ? null : latestSensor.sensorCount();
        return new PassengerSummaryDto(device.id(), device.name(), device.terminalNo(), from, to, cap,
                ledger.capacitySource(), actual, latestActual == null ? null : latestActual.visit().stopVisitTime(),
                sensor, latestSensor == null ? null : latestSensor.visit().stopVisitTime(),
                latestCompared == null ? null : latestCompared.difference(),
                latestCompared == null ? null : latestCompared.visit().stopVisitTime(),
                actual != null && actual > cap, sensor != null && sensor > cap,
                actual == null ? 0 : Math.max(0, actual - cap), sensor == null ? 0 : Math.max(0, sensor - cap),
                ledger.rows().size(), compared, matched, compared - matched, overCapacity, missingBms, missingSensor,
                compared == 0 ? null : Math.round(matched * 10000.0 / compared) / 100.0,
                maxActual, maxSensor, lastUpdated, ledger.truncated());
    }

    /** Platform alarm for a new mismatch at this stop visit (one per visit). @return its dbo.alarms id */
    private long raiseMismatchAlarm(DeviceRef d, Row r) {
        Map<String, Object> payload = details(d, r, SENSOR_MISMATCH);
        String raw;
        try {
            raw = json.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            raw = null;
        }
        return repo.upsertPlatformAlarm(d.tenantId(), d.id(), AlertSql.PASSENGER_COUNT_MISMATCH,
                "PAX-MISMATCH-" + r.visit().stopId(), r.visit().stopVisitTime(), MISMATCH_SEVERITY,
                r.visit().lat(), r.visit().lon(), r.visit().stopName() + ": sensor " + r.sensorCount() + ", BMS "
                        + r.actualCount() + " (difference " + signed(r.difference()) + ")", raw);
    }

    private void notify(DeviceRef d, Row r, String type, List<Long> users, Long alarmId) {
        if (users.isEmpty()) {
            return;
        }
        String title;
        String body;
        int severity;
        String when = r.visit().stopName() + " at " + r.visit().stopVisitTime();
        switch (type) {
            case ACTUAL_OVER_CAPACITY -> {
                title = d.name() + " over capacity (BMS): " + r.actualCount() + "/" + r.busCapacity();
                body = d.name() + " (" + d.terminalNo() + ") carried " + r.actualCount() + " passengers by BMS count, "
                        + r.actualOverCapacityBy() + " over its capacity of " + r.busCapacity() + ", after " + when;
                severity = 2;
            }
            case SENSOR_OVER_CAPACITY -> {
                title = d.name() + " over capacity (sensor): " + r.sensorCount() + "/" + r.busCapacity();
                body = d.name() + " (" + d.terminalNo() + ") carried " + r.sensorCount() + " passengers by IR sensor "
                        + "count, " + r.sensorOverCapacityBy() + " over its capacity of " + r.busCapacity() + ", after " + when;
                severity = 2;
            }
            default -> {
                title = d.name() + " passenger count mismatch: sensor " + r.sensorCount() + ", BMS " + r.actualCount();
                body = d.name() + " (" + d.terminalNo() + ") IR sensor count " + r.sensorCount() + " vs BMS actual "
                        + r.actualCount() + " (difference " + signed(r.difference()) + ") after " + when;
                severity = MISMATCH_SEVERITY;
            }
        }
        Map<String, Object> details = details(d, r, type);
        if (alarmId != null) {
            details.put("alarmId", alarmId); // GET /api/v1/alerts/{alarmId}
        }
        for (long userId : users) {
            notifications.notify(d.tenantId(), userId, NotificationService.TYPE_SENSOR, severity, title, body,
                    "DEVICE", d.id(), details);
        }
        if (alarmId != null) {
            // Push to the SafeFare Admin app after commit, like vendor alarms (GET /api/v1/alerts/{alarmId}).
            events.publishEvent(new PushEvents.AlertsCreated(d.tenantId(), List.of(alarmId), users));
        }
    }

    private static Map<String, Object> details(DeviceRef d, Row r, String type) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", type.equals(SENSOR_MISMATCH) ? "PASSENGER_COUNT_MISMATCH" : "PASSENGER_OVER_CAPACITY");
        details.put("alertType", type);
        details.put("deviceId", d.id());
        details.put("deviceName", d.name());
        details.put("terminalNo", d.terminalNo());
        details.put("stopId", r.visit().stopId());
        details.put("stopName", r.visit().stopName());
        details.put("stopVisitTime", r.visit().stopVisitTime().toString());
        details.put("busCapacity", r.busCapacity());
        details.put("actualCount", r.actualCount());
        details.put("sensorCount", r.sensorCount());
        details.put("difference", r.difference());
        details.put("actualOverCapacityBy", r.actualOverCapacityBy());
        details.put("sensorOverCapacityBy", r.sensorOverCapacityBy());
        return details;
    }

    private static String signed(Integer v) {
        return v == null ? "?" : (v > 0 ? "+" + v : String.valueOf(v));
    }

    private static Instant latest(Instant a, Instant b) {
        return a == null ? b : (b == null || a.isAfter(b) ? a : b);
    }
}
