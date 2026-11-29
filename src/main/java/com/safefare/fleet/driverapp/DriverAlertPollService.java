package com.safefare.fleet.driverapp;

import com.safefare.fleet.alert.AlertRepository;
import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.alert.AlertRepository.DriverPollCount;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.driver.DriverRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Notification polling for the driver app: AI events and alarms of the signed-in driver, grouped by severity
 * (CRITICAL / HIGH / MEDIUM / LOW). An alarm belongs to the driver when it names the driver, otherwise when the
 * driver was assigned to the vehicle (device) at the alarm time. Details of one alert: GET /api/v1/alerts/{id}.
 */
@Service
public class DriverAlertPollService {

    /** A poll with afterId still looks back at most this far (alarms stored late by the vendor sync). */
    private static final Duration CURSOR_LOOKBACK = Duration.ofDays(7);

    /** Stored severity 1..4 (ck_alarms_severity). */
    public enum Severity {
        CRITICAL((short) 1), HIGH((short) 2), MEDIUM((short) 3), LOW((short) 4);

        public final short level;

        Severity(short level) {
            this.level = level;
        }

        static Severity of(short level) {
            return switch (level) {
                case 1 -> CRITICAL;
                case 2 -> HIGH;
                case 3 -> MEDIUM;
                default -> LOW;
            };
        }
    }

    /** One AI event or alarm. category: AI_EVENT or ALARM; id is the key for GET /api/v1/alerts/{id}. */
    public record PollAlert(long id, String vendorAlarmId, String category, String severity, short severityLevel,
                            Instant alarmTime, Instant endedAt, int alarmTypeId, String alarmName, long deviceId,
                            String vehicleName, String terminalNo, Long driverId, String driverName, Float speedKmh,
                            Double lat, Double lon, String address, Integer durationSeconds, String mediaStatus,
                            String handlingStatus, String handlingOutcome) {
    }

    public record SeverityGroup(String severity, short severityLevel, int count, int open, List<PollAlert> items) {
    }

    /** truncated = more alerts matched than {@code limit}; the older ones are left out of items (counts are full). */
    public record CategoryGroup(String category, int total, int open, boolean truncated, List<SeverityGroup> bySeverity) {
    }

    public record SeverityCount(String severity, short severityLevel, int total, int aiEvents, int alarms, int open) {
    }

    public record VehicleRef(Long deviceId, String vehicleName, String terminalNo, Instant assignedFrom) {
    }

    /**
     * lastId: pass it as afterId in the next poll to receive only newer alerts (equals afterId when nothing new).
     * hasNew: at least one alert matched this poll.
     */
    public record DriverAlertPoll(Instant serverTime, Instant from, Long afterId, Long lastId, boolean hasNew,
                                  long driverId, String driverName, VehicleRef currentVehicle, int total,
                                  List<SeverityCount> severityCounts, CategoryGroup aiEvents, CategoryGroup alarms) {
    }

    private final AlertRepository alerts;
    private final DriverRepository drivers;

    public DriverAlertPollService(AlertRepository alerts, DriverRepository drivers) {
        this.alerts = alerts;
        this.drivers = drivers;
    }

    /**
     * First call (no afterId): alerts of the last {@code hours}. Later calls: alerts with id above afterId (looking
     * back at most 7 days). Each category returns at most {@code limit} items, newest first within each severity.
     */
    @Transactional(readOnly = true)
    public DriverAlertPoll poll(long tenantId, DriverRepository.Row driver, Long afterId, int hours, boolean openOnly,
                                int limit) {
        Instant now = Times.now();
        Instant from = now.minus(afterId == null ? Duration.ofHours(hours) : CURSOR_LOOKBACK);
        Instant to = now.plus(Duration.ofMinutes(5)); // device clocks may run slightly ahead
        List<DriverPollCount> counts = alerts.driverPollCounts(tenantId, driver.id(), from, to, afterId, openOnly);
        CategoryGroup ai = group("AI_EVENT", "AI", counts, tenantId, driver.id(), from, to, afterId, openOnly, limit);
        CategoryGroup alarms = group("ALARM", "ROUTINE", counts, tenantId, driver.id(), from, to, afterId, openOnly, limit);

        List<SeverityCount> severityCounts = new ArrayList<>();
        int total = 0;
        for (Severity s : Severity.values()) {
            int sAi = sum(counts, s, "AI", false);
            int sAlarm = sum(counts, s, "ROUTINE", false);
            severityCounts.add(new SeverityCount(s.name(), s.level, sAi + sAlarm, sAi, sAlarm,
                    sum(counts, s, "AI", true) + sum(counts, s, "ROUTINE", true)));
            total += sAi + sAlarm;
        }
        // First call: the cursor covers the whole lookback, so older alarms beyond `hours` are not reported as new later.
        Long lastId = afterId == null
                ? alerts.driverMaxAlarmId(tenantId, driver.id(), now.minus(CURSOR_LOOKBACK), to)
                : counts.stream().map(DriverPollCount::maxId).max(Long::compare).orElse(afterId);
        VehicleRef vehicle = drivers.currentOfDriver(tenantId, driver.id(), now)
                .map(a -> new VehicleRef(a.deviceId(), a.deviceName(), a.terminalNo(), a.assignedFrom())).orElse(null);
        return new DriverAlertPoll(now, from, afterId, lastId, total > 0, driver.id(), driver.name(), vehicle, total,
                severityCounts, ai, alarms);
    }

    private CategoryGroup group(String category, String kind, List<DriverPollCount> counts, long tenantId,
                                long driverId, Instant from, Instant to, Long afterId, boolean openOnly, int limit) {
        int total = counts.stream().filter(c -> kind.equals(c.kind())).mapToInt(DriverPollCount::total).sum();
        int open = counts.stream().filter(c -> kind.equals(c.kind())).mapToInt(DriverPollCount::open).sum();
        List<PollAlert> items = total == 0 ? List.of()
                : alerts.driverPoll(tenantId, driverId, from, to, afterId, openOnly, kind, limit).stream()
                .map(DriverAlertPollService::alert).toList();
        List<SeverityGroup> bySeverity = new ArrayList<>();
        for (Severity s : Severity.values()) {
            List<PollAlert> mine = items.stream().filter(a -> a.severityLevel() == s.level)
                    .sorted((x, y) -> y.alarmTime().compareTo(x.alarmTime())).toList();
            bySeverity.add(new SeverityGroup(s.name(), s.level, sum(counts, s, kind, false), sum(counts, s, kind, true),
                    mine));
        }
        return new CategoryGroup(category, total, open, total > items.size(), bySeverity);
    }

    private static int sum(List<DriverPollCount> counts, Severity s, String kind, boolean open) {
        return counts.stream().filter(c -> kind.equals(c.kind()) && Severity.of(c.severity()) == s)
                .mapToInt(c -> open ? c.open() : c.total()).sum();
    }

    private static PollAlert alert(AlertRow a) {
        Severity s = Severity.of(a.severity());
        return new PollAlert(a.id(), a.vendorAlarmId(), "ROUTINE".equals(a.kind()) ? "ALARM" : "AI_EVENT", s.name(),
                a.severity(), a.alarmTime(), a.endedAt(), a.alarmTypeId(), a.alarmName(), a.deviceId(), a.deviceName(),
                a.terminalNo(), a.driverId(), a.driverName(), a.speedKmh(), a.lat(), a.lon(), a.address(),
                a.durationSeconds(), a.mediaStatus(), a.handlingStatus(), a.handlingOutcome());
    }
}
