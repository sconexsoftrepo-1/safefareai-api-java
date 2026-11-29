package com.safefare.fleet.alert;

import com.safefare.fleet.alert.AlertRepository.ActionRow;
import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.alert.AlertRepository.EvidenceRow;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.notification.NotificationService;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.user.User;
import com.safefare.fleet.user.UserRepository;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Alerts and Safety Events workflow on locally stored alarms: search and filtering, acknowledgement, assignment,
 * resolution, comments and evidence. Alarms are stored by GET /alarms/ai and /alarms/routine (vendor sync);
 * handling state is local only and never sent to the vendor.
 */
@Service
public class AlertService {

    public static final Set<String> OPEN = Set.of("NEW", "ACKNOWLEDGED", "IN_PROGRESS");
    private static final Set<String> CLOSED = Set.of("RESOLVED", "DISMISSED");
    private static final Duration DEFAULT_RANGE = Duration.ofDays(7);
    private static final Duration MAX_RANGE = Duration.ofDays(92);

    public record AlertDetailDto(AlertRow alert, List<ActionRow> actions, List<EvidenceRow> evidence) {
    }

    public record NoteRequest(@Size(max = 1000) String note) {
    }

    public record AssignRequest(@NotNull Long assigneeUserId, @Size(max = 1000) String note) {
    }

    public record ResolveRequest(
            @NotNull @Pattern(regexp = "CONFIRMED_ALARM|FALSE_POSITIVE|TEST|DISPATCH_EMERGENCY|DISPATCH_TERMINAL|VOICE_COMMAND")
            String outcome,
            @Size(max = 1000) String note) {
    }

    public record CommentRequest(@NotNull @Size(min = 1, max = 1000) String note) {
    }

    /**
     * One step of the high-priority closure. Steps are taken in order 1-5; step 5 closes the alert and needs an
     * outcome (same values as resolve).
     */
    public record StepRequest(@NotNull @jakarta.validation.constraints.Min(1) @jakarta.validation.constraints.Max(5) Integer stepNo,
                              @Size(max = 1000) String note,
                              @Pattern(regexp = "CONFIRMED_ALARM|FALSE_POSITIVE|TEST|DISPATCH_EMERGENCY|DISPATCH_TERMINAL|VOICE_COMMAND")
                              String outcome) {
    }

    public record StepDto(int stepNo, String label, boolean done, ActionRow action) {
    }

    public record StepsDto(long alertId, String handlingStatus, int completed, Integer nextStep, List<StepDto> steps) {
    }

    /** Default labels of the 5-step closure for critical alarms. */
    public static final List<String> STEP_LABELS = List.of(
            "Acknowledge and review the evidence",
            "Contact the driver",
            "Take action (voice command, terminal dispatch or emergency dispatch)",
            "Verify the outcome",
            "Close with an outcome");

    public record SearchParams(Instant from, Instant to, List<String> statuses, boolean openOnly, List<Short> severities,
                               List<Integer> alarmTypeIds, List<Long> deviceIds, Long driverId, Long assigneeUserId,
                               String kind, String keyword, int pageNumber, int pageSize) {
    }

    private final AlertRepository alerts;
    private final DeviceRepository devices;
    private final UserRepository users;
    private final NotificationService notifications;
    private final AuditService audit;

    public AlertService(AlertRepository alerts, DeviceRepository devices, UserRepository users,
                        NotificationService notifications, AuditService audit) {
        this.alerts = alerts;
        this.devices = devices;
        this.users = users;
        this.notifications = notifications;
        this.audit = audit;
    }

    /** One alarm type in the detection ranking; percent is its share of all detections (1 decimal). */
    public record RankedType(int rank, int alarmTypeId, String code, String alarmName, String kind, short category,
                             short defaultSeverity, int detections, double percent, int open, int resolved,
                             int dismissed, int falsePositives, int severe, int vehicles, int drivers,
                             Integer avgSpeedKmh, Instant firstDetectedAt, Instant lastDetectedAt) {
    }

    /** Alert / alarm name with its number of detections. */
    public record NameCount(String name, int count) {
    }

    /** Only the names and counts of {@link #ranking}, most detections first. */
    @Transactional(readOnly = true)
    public List<NameCount> rankingNames(long tenantId, SearchParams s, boolean includeZero, Integer limit) {
        return alerts.detectionsByType(tenantId, query(s), includeZero).stream()
                .limit(limit == null ? Long.MAX_VALUE : limit)
                .map(t -> new NameCount(t.alarmName(), t.detections())).toList();
    }

    public record DetectionRanking(Instant from, Instant to, int totalDetections, int typesDetected,
                                   List<RankedType> items) {
    }

    /**
     * Alert types ranked by number of detections, most first, for the same filters as {@link #search} (default last
     * 7 days, at most 92). includeZero lists the active types without detections at the end; limit keeps the top N.
     */
    @Transactional(readOnly = true)
    public DetectionRanking ranking(long tenantId, SearchParams s, boolean includeZero, Integer limit) {
        AlertRepository.Query q = query(s);
        List<AlertRepository.TypeDetections> rows = alerts.detectionsByType(tenantId, q, includeZero);
        int total = rows.stream().mapToInt(AlertRepository.TypeDetections::detections).sum();
        List<RankedType> items = new java.util.ArrayList<>();
        int rank = 0;
        int previous = -1;
        for (int i = 0; i < rows.size() && (limit == null || i < limit); i++) {
            AlertRepository.TypeDetections t = rows.get(i);
            if (t.detections() != previous) { // equal counts share a rank (1, 2, 2, 4)
                rank = i + 1;
                previous = t.detections();
            }
            items.add(new RankedType(rank, t.alarmTypeId(), t.code(), t.alarmName(), t.kind(), t.category(),
                    t.defaultSeverity(), t.detections(),
                    total == 0 ? 0 : Math.round(t.detections() * 1000.0 / total) / 10.0, t.open(), t.resolved(),
                    t.dismissed(), t.falsePositives(), t.severe(), t.vehicles(), t.drivers(), t.avgSpeedKmh(),
                    t.firstDetectedAt(), t.lastDetectedAt()));
        }
        return new DetectionRanking(q.from(), q.to(), total, (int) rows.stream().filter(t -> t.detections() > 0).count(),
                items);
    }

    /** Defaults to the last 7 days; at most 92 days. */
    @Transactional(readOnly = true)
    public Page<AlertRow> search(long tenantId, SearchParams s) {
        return alerts.search(tenantId, query(s));
    }

    private AlertRepository.Query query(SearchParams s) {
        TimeRanges.Range range = TimeRanges.of(s.from(), s.to(), DEFAULT_RANGE, MAX_RANGE);
        List<String> statuses = s.openOnly() ? List.copyOf(OPEN) : s.statuses();
        if (statuses != null && statuses.stream().anyMatch(x -> !OPEN.contains(x) && !CLOSED.contains(x))) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "status must be NEW, ACKNOWLEDGED, IN_PROGRESS, RESOLVED or DISMISSED");
        }
        if (s.kind() != null && !Set.of("AI", "ROUTINE").contains(s.kind())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "kind must be AI or ROUTINE");
        }
        return new AlertRepository.Query(range.from(), range.to(), statuses, s.severities(),
                s.alarmTypeIds(), s.deviceIds(), s.driverId(), s.assigneeUserId(), s.kind(),
                s.keyword() == null || s.keyword().isBlank() ? null : s.keyword().trim(), s.pageNumber(), s.pageSize());
    }

    @Transactional(readOnly = true)
    public AlertDetailDto get(long tenantId, long id) {
        AlertRow a = load(tenantId, id);
        return new AlertDetailDto(a, alerts.actions(tenantId, id), alerts.evidence(tenantId, List.of(id)));
    }

    @Transactional(readOnly = true)
    public List<ActionRow> actions(long tenantId, long id) {
        load(tenantId, id);
        return alerts.actions(tenantId, id);
    }

    @Transactional(readOnly = true)
    public List<EvidenceRow> evidence(long tenantId, long id) {
        load(tenantId, id);
        return alerts.evidence(tenantId, List.of(id));
    }

    /** Video timeline markers: alarms of one device within [from, to] (at most 7 days, 500 markers). */
    @Transactional(readOnly = true)
    public List<AlertRow> markers(long tenantId, long deviceId, Instant from, Instant to) {
        devices.findActive(tenantId, deviceId).orElseThrow(() -> ApiException.notFound("Device"));
        TimeRanges.Range range = TimeRanges.of(from, to, Duration.ofDays(1), Duration.ofDays(7));
        return alerts.forDevice(tenantId, deviceId, range.from(), range.to(), 500);
    }

    @Transactional
    public AlertDetailDto acknowledge(AuthPrincipal actor, long id, String note) {
        return move(actor, id, Set.of("NEW"), "ACKNOWLEDGED", null, false, "ACKNOWLEDGE", null, note);
    }

    /** Assigns an open alert to an active user of the tenant (status IN_PROGRESS) and notifies the assignee. */
    @Transactional
    public AlertDetailDto assign(AuthPrincipal actor, long id, AssignRequest req) {
        User assignee = users.findById(req.assigneeUserId())
                .filter(u -> u.getTenantId() == actor.tenantId() && u.getDeletedAt() == null && "ACTIVE".equals(u.getStatus()))
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_REFERENCE, "Unknown or inactive assignee"));
        AlertDetailDto result = move(actor, id, OPEN, "IN_PROGRESS", null, false, "ASSIGN", assignee.getId(), req.note());
        AlertRow a = result.alert();
        notifications.notify(actor.tenantId(), assignee.getId(), NotificationService.TYPE_ALARM, a.severity(),
                "Alert assigned: " + a.alarmName(), a.deviceName() + " at " + a.alarmTime(), "ALARM", a.id());
        return result;
    }

    @Transactional
    public AlertDetailDto resolve(AuthPrincipal actor, long id, ResolveRequest req) {
        String note = req.note() == null ? "Outcome: " + req.outcome() : "Outcome: " + req.outcome() + ". " + req.note();
        return move(actor, id, OPEN, "RESOLVED", req.outcome(), true, "CLOSE", null, note);
    }

    @Transactional
    public AlertDetailDto dismiss(AuthPrincipal actor, long id, String note) {
        return move(actor, id, OPEN, "DISMISSED", "FALSE_POSITIVE", true, "FALSE_POSITIVE", null, note);
    }

    @Transactional
    public AlertDetailDto reopen(AuthPrincipal actor, long id, String note) {
        return move(actor, id, CLOSED, "ACKNOWLEDGED", null, false, "REOPEN", null, note);
    }

    @Transactional
    public AlertDetailDto comment(AuthPrincipal actor, long id, String note) {
        AlertRow a = load(actor.tenantId(), id);
        alerts.addAction(actor.tenantId(), id, a.alarmTime(), "COMMENT", actor.userId(), null, note.trim());
        return get(actor.tenantId(), id);
    }

    @Transactional(readOnly = true)
    public StepsDto steps(long tenantId, long id) {
        AlertRow a = load(tenantId, id);
        List<ActionRow> stepActions = alerts.actions(tenantId, id).stream().filter(x -> x.stepNo() != null).toList();
        List<StepDto> steps = new java.util.ArrayList<>();
        for (int i = 1; i <= STEP_LABELS.size(); i++) {
            int n = i;
            ActionRow done = stepActions.stream().filter(x -> x.stepNo() == n).reduce((x, y) -> y).orElse(null);
            steps.add(new StepDto(n, STEP_LABELS.get(n - 1), done != null, done));
        }
        int completed = alerts.lastStep(tenantId, id);
        Integer next = completed >= STEP_LABELS.size() || CLOSED.contains(a.handlingStatus()) ? null : completed + 1;
        return new StepsDto(id, a.handlingStatus(), completed, next, steps);
    }

    /**
     * Records the next step. Step 1 on a NEW alert also acknowledges it; step 5 resolves it with the outcome.
     * 409 when the alert is closed or the step is out of order.
     */
    @Transactional
    public StepsDto step(AuthPrincipal actor, long id, StepRequest req) {
        long tenantId = actor.tenantId();
        AlertRow a = load(tenantId, id);
        if (CLOSED.contains(a.handlingStatus())) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "The alert is " + a.handlingStatus() + "; reopen it first");
        }
        int expected = alerts.lastStep(tenantId, id) + 1;
        if (req.stepNo() != expected) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "The next step is " + expected);
        }
        boolean last = req.stepNo() == STEP_LABELS.size();
        if (last && req.outcome() == null) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "outcome is required for step 5");
        }
        String note = Rows.trimToNull(req.note());
        alerts.addStep(tenantId, id, a.alarmTime(), req.stepNo().shortValue(), actor.userId(), note);
        if (req.stepNo() == 1 && "NEW".equals(a.handlingStatus())) {
            alerts.transition(tenantId, id, Set.of("NEW"), "ACKNOWLEDGED", null, actor.userId(), false);
        } else if (last) {
            alerts.transition(tenantId, id, OPEN, "RESOLVED", req.outcome(), actor.userId(), true);
            alerts.addAction(tenantId, id, a.alarmTime(), "CLOSE", actor.userId(), null, "Outcome: " + req.outcome());
        }
        audit.record(tenantId, actor.userId(), "ALERT_HIGH_PRIORITY_STEP", "ALARM", id, Map.of("status", a.handlingStatus()),
                Map.of("step", req.stepNo()));
        return steps(tenantId, id);
    }

    private AlertDetailDto move(AuthPrincipal actor, long id, Set<String> from, String to, String outcome, boolean closing,
                                String actionType, Long assignee, String note) {
        long tenantId = actor.tenantId();
        AlertRow a = load(tenantId, id);
        if (!alerts.transition(tenantId, id, from, to, outcome, actor.userId(), closing)) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED,
                    "The alert is " + a.handlingStatus() + "; this action needs status " + String.join(" or ", from.stream().sorted().toList()));
        }
        alerts.addAction(tenantId, id, a.alarmTime(), actionType, actor.userId(), assignee, note);
        audit.record(tenantId, actor.userId(), "ALERT_" + actionType, "ALARM", id,
                Map.of("status", a.handlingStatus()), Map.of("status", to));
        return get(tenantId, id);
    }

    private AlertRow load(long tenantId, long id) {
        return alerts.find(tenantId, id).orElseThrow(() -> ApiException.notFound("Alert"));
    }
}
