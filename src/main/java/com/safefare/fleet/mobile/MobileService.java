package com.safefare.fleet.mobile;

import com.safefare.fleet.alert.AlertRepository;
import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.alert.AlertRepository.SeverityKindCount;
import com.safefare.fleet.alert.AlertService;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.dispatch.DispatchRepository;
import com.safefare.fleet.dispatch.DispatchRepository.Stage;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Fleet owner mobile app: alerts grouped by severity (HIGH / MEDIUM / LOW / NORMAL) and category (all alerts, AI
 * events, alarms), and dispatched trips grouped by stage (current / upcoming / completed). Local data only.
 */
@Service
public class MobileService {

    private static final Duration DEFAULT_RANGE = Duration.ofDays(7);
    private static final Duration MAX_RANGE = Duration.ofDays(92);
    static final int MAX_PREVIEW = 20;

    /** Mobile severity levels over the stored severity 1 (severe) .. 4 (notice). */
    public enum Severity {
        HIGH((short) 1, "Severe"), MEDIUM((short) 2, "Moderate"), LOW((short) 3, "General"), NORMAL((short) 4, "Notice");

        public final short level;
        public final String label;

        Severity(short level, String label) {
            this.level = level;
            this.label = label;
        }

        /** Severity 4 and anything above it (or missing) is NORMAL. */
        public static Severity of(Short level) {
            if (level == null) {
                return NORMAL;
            }
            return switch (level) {
                case 1 -> HIGH;
                case 2 -> MEDIUM;
                case 3 -> LOW;
                default -> NORMAL;
            };
        }

        static Severity parse(String value) {
            try {
                return valueOf(value.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new ApiException(ErrorCode.INVALID_VALUE, "severity must be HIGH, MEDIUM, LOW or NORMAL");
            }
        }
    }

    /** ALL = every alert (AI events and alarms); AI_EVENTS = AI / video detections; ALARMS = routine device alarms. */
    public enum Category {
        ALL(null), AI_EVENTS("AI"), ALARMS("ROUTINE");

        final String kind;

        Category(String kind) {
            this.kind = kind;
        }

        static Category parse(String value) {
            if (value == null || value.isBlank()) {
                return ALL;
            }
            try {
                return valueOf(value.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new ApiException(ErrorCode.INVALID_VALUE, "category must be ALL, AI_EVENTS or ALARMS");
            }
        }
    }

    /** Compact alert for mobile lists; full detail is GET /api/v1/alerts/{id}. category: AI_EVENT or ALARM. */
    public record MobileAlert(long id, Instant alarmTime, String severity, short severityLevel, String severityLabel,
                              String category, int alarmTypeId, String alarmName, long deviceId, String deviceName,
                              String terminalNo, Long driverId, String driverName, Float speedKmh, Double lat, Double lon,
                              String address, Integer durationSeconds, String mediaStatus, String handlingStatus) {
    }

    /** Counts of one severity: alerts = aiEvents + alarms; open = not yet resolved or dismissed. */
    public record SeverityBucket(String severity, short severityLevel, String severityLabel, int alerts, int aiEvents,
                                 int alarms, int open, int openAiEvents, int openAlarms, List<MobileAlert> latest) {
    }

    public record SeveritySummary(Instant from, Instant to, boolean openOnly, int totalAlerts, int totalAiEvents,
                                  int totalAlarms, int totalOpen, List<SeverityBucket> severities) {
    }

    public record StageBucket(String stage, long count, List<DispatchRepository.Row> latest) {
    }

    /** completedFrom / completedTo: window of the COMPLETED count; upcomingTo: upcoming trips start before it. */
    public record TripSummary(Instant now, Instant completedFrom, Instant completedTo, Instant upcomingTo,
                              List<StageBucket> stages) {
    }

    public record HomeDto(SeveritySummary alerts, TripSummary trips) {
    }

    /** Filters shared by the alert endpoints. */
    public record AlertFilter(Instant from, Instant to, boolean openOnly, Long deviceId, Long driverId) {
    }

    private final AlertRepository alerts;
    private final DispatchRepository dispatches;

    public MobileService(AlertRepository alerts, DispatchRepository dispatches) {
        this.alerts = alerts;
        this.dispatches = dispatches;
    }

    // ---- alerts -------------------------------------------------------------------------------------

    /** Counts per severity and category (default last 7 days, at most 92), with the latest {@code preview} of each. */
    @Transactional(readOnly = true)
    public SeveritySummary severitySummary(long tenantId, AlertFilter f, String category, int preview) {
        TimeRanges.Range range = TimeRanges.of(f.from(), f.to(), DEFAULT_RANGE, MAX_RANGE);
        Category c = Category.parse(category);
        List<SeverityKindCount> counts = alerts.countBySeverityAndKind(tenantId,
                query(tenantId, range, f, null, null, 1, 1));
        List<SeverityBucket> buckets = new ArrayList<>();
        int all = 0, ai = 0, routine = 0, open = 0;
        for (Severity s : Severity.values()) {
            int sAi = 0, sRoutine = 0, sOpenAi = 0, sOpenRoutine = 0;
            for (SeverityKindCount k : counts) {
                if (Severity.of(k.severity()) != s) {
                    continue;
                }
                if ("AI".equals(k.kind())) {
                    sAi += k.total();
                    sOpenAi += k.open();
                } else {
                    sRoutine += k.total();
                    sOpenRoutine += k.open();
                }
            }
            List<MobileAlert> latest = preview <= 0 ? List.of()
                    : alerts.search(tenantId, query(tenantId, range, f, s, c.kind, 1, preview)).getContent()
                    .stream().map(MobileService::alert).toList();
            buckets.add(new SeverityBucket(s.name(), s.level, s.label, sAi + sRoutine, sAi, sRoutine,
                    sOpenAi + sOpenRoutine, sOpenAi, sOpenRoutine, latest));
            all += sAi + sRoutine;
            ai += sAi;
            routine += sRoutine;
            open += sOpenAi + sOpenRoutine;
        }
        return new SeveritySummary(range.from(), range.to(), f.openOnly(), all, ai, routine, open, buckets);
    }

    /** Alerts of one severity (or all severities when null) and category, newest first. */
    @Transactional(readOnly = true)
    public Page<MobileAlert> alerts(long tenantId, AlertFilter f, String severity, String category,
                                    int pageNumber, int pageSize) {
        TimeRanges.Range range = TimeRanges.of(f.from(), f.to(), DEFAULT_RANGE, MAX_RANGE);
        Severity s = severity == null || severity.isBlank() ? null : Severity.parse(severity);
        Page<AlertRow> page = alerts.search(tenantId,
                query(tenantId, range, f, s, Category.parse(category).kind, pageNumber, pageSize));
        return page.map(MobileService::alert);
    }

    private static AlertRepository.Query query(long tenantId, TimeRanges.Range range, AlertFilter f, Severity s,
                                               String kind, int pageNumber, int pageSize) {
        List<Short> severities = s == null ? null
                : s == Severity.NORMAL ? Arrays.asList((short) 4, (short) 5, (short) 6, (short) 7, (short) 8, (short) 9)
                : List.of(s.level);
        return new AlertRepository.Query(range.from(), range.to(), f.openOnly() ? List.copyOf(AlertService.OPEN) : null,
                severities, null, f.deviceId() == null ? null : List.of(f.deviceId()), f.driverId(), null, kind, null,
                pageNumber, pageSize);
    }

    static MobileAlert alert(AlertRow a) {
        Severity s = Severity.of(a.severity());
        return new MobileAlert(a.id(), a.alarmTime(), s.name(), a.severity(), s.label,
                "ROUTINE".equals(a.kind()) ? "ALARM" : "AI_EVENT", a.alarmTypeId(), a.alarmName(), a.deviceId(),
                a.deviceName(), a.terminalNo(), a.driverId(), a.driverName(), a.speedKmh(), a.lat(), a.lon(),
                a.address(), a.durationSeconds(), a.mediaStatus(), a.handlingStatus());
    }

    // ---- trips --------------------------------------------------------------------------------------

    /**
     * Number of current, upcoming and completed trips with the first {@code preview} of each. Completed: completed in
     * [from, to) (default last 7 days, at most 92). Upcoming: not yet over and starting within {@code upcomingDays}.
     */
    @Transactional(readOnly = true)
    public TripSummary tripSummary(long tenantId, Instant from, Instant to, int upcomingDays, Long driverId,
                                   Long deviceId, int preview) {
        Instant now = Times.now();
        TimeRanges.Range completed = TimeRanges.of(from, to, DEFAULT_RANGE, MAX_RANGE);
        Instant upcomingTo = now.plus(Duration.ofDays(upcomingDays));
        int size = Math.max(1, preview);
        List<StageBucket> stages = new ArrayList<>();
        for (Stage stage : Stage.values()) {
            Page<DispatchRepository.Row> page = search(tenantId, stage, now, completed, upcomingTo, driverId, deviceId,
                    1, size);
            stages.add(new StageBucket(stage.name(), page.getTotalElements(),
                    preview <= 0 ? List.of() : page.getContent()));
        }
        return new TripSummary(now, completed.from(), completed.to(), upcomingTo, stages);
    }

    @Transactional(readOnly = true)
    public Page<DispatchRepository.Row> trips(long tenantId, String stage, Instant from, Instant to, int upcomingDays,
                                              Long driverId, Long deviceId, int pageNumber, int pageSize) {
        Stage st;
        try {
            st = Stage.valueOf(stage.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "stage must be CURRENT, UPCOMING or COMPLETED");
        }
        Instant now = Times.now();
        return search(tenantId, st, now, TimeRanges.of(from, to, DEFAULT_RANGE, MAX_RANGE),
                now.plus(Duration.ofDays(upcomingDays)), driverId, deviceId, pageNumber, pageSize);
    }

    private Page<DispatchRepository.Row> search(long tenantId, Stage stage, Instant now, TimeRanges.Range completed,
                                                Instant upcomingTo, Long driverId, Long deviceId, int pageNumber,
                                                int pageSize) {
        Instant from = stage == Stage.COMPLETED ? completed.from() : now;
        Instant to = stage == Stage.COMPLETED ? completed.to() : upcomingTo;
        return dispatches.searchStage(tenantId, stage, now, from, to, driverId, deviceId, pageNumber,
                Math.min(pageSize, PageRequests.MAX_PAGE_SIZE));
    }

    // ---- home ---------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public HomeDto home(long tenantId, AlertFilter f, int upcomingDays, int preview) {
        return new HomeDto(severitySummary(tenantId, f, null, preview),
                tripSummary(tenantId, f.from(), f.to(), upcomingDays, f.driverId(), f.deviceId(), preview));
    }
}
