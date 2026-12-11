package com.safefare.fleet.dispatch;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.dispatch.DispatchRepository.ChecklistRef;
import com.safefare.fleet.dispatch.DispatchRepository.LeaveRef;
import com.safefare.fleet.dispatch.DispatchRepository.Row;
import com.safefare.fleet.dispatch.DispatchRepository.SwapRow;
import com.safefare.fleet.dispatch.DispatchRepository.Values;
import com.safefare.fleet.dispatch.DispatchRepository.VehicleRef;
import com.safefare.fleet.dispatch.DispatchRepository.Waypoint;
import com.safefare.fleet.driver.DriverRepository;
import com.safefare.fleet.driver.DriverService;
import com.safefare.fleet.journey.JourneyService;
import com.safefare.fleet.notification.NotificationService;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.workforce.WorkforceRepository;
import com.safefare.fleet.workforce.WorkforceRepository.ShiftRow;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Mobile Driver Assignment, Dispatch Verification, Driver Conflict Detection and Resolution, Driver Swap and
 * Reassignment Approval, plus the driver's trip acceptance flow (used by the driver app).
 * <p>
 * Status flow: ASSIGNED -> ACCEPTED -> IN_PROGRESS -> COMPLETED; ASSIGNED/ACCEPTED -> DECLINED (driver);
 * ASSIGNED/ACCEPTED/DECLINED -> CANCELLED (owner). Editing a dispatch or approving a swap sends it back to ASSIGNED.
 * A BLOCKING conflict prevents creating, editing or reassigning; WARNINGs are reported only.
 * <p>
 * A dispatch is one From-To journey inside the driver's shift: starting it needs an open shift (one shift holds many
 * dispatches), completing it never ends the shift, and only the driver starts and completes it. GPS only records
 * the departure / arrival times and, on arrival, asks the driver to confirm (arrivalStatus DETECTED).
 */
@Service
public class DispatchService {

    public static final String BLOCKING = "BLOCKING";
    public static final String WARNING = "WARNING";

    /** Scheduled duty above this per day is reported as LONG_DUTY. */
    static final Duration MAX_DAILY_DUTY = Duration.ofHours(10);
    private static final Duration MAX_DISPATCH = Duration.ofDays(3);
    private static final Set<Short> ONLINE = Set.of((short) 1, (short) 2, (short) 5);
    private static final Set<String> EDITABLE = Set.of("ASSIGNED", "ACCEPTED", "DECLINED");

    static final int MAX_WAYPOINTS = 25;

    /**
     * Create / update body. origin / destination are the From / To addresses (aliases fromAddress / toAddress), with
     * their coordinates (aliases pickupLat / pickupLon) and Google Place IDs. With destination coordinates GPS detects
     * the arrival: inside destinationRadiusM (20..5000 m, default fleet.dispatch-gps.destination-radius-m, 200) for
     * destinationDwellSeconds (10..3600 s, default fleet.dispatch-gps.arrival-dwell, 120). originRadiusM: departure
     * zone. waypoints, routePolyline (encoded polyline), estimatedDistanceM and estimatedDurationS describe the
     * planned route. Every new field is optional, so existing callers are unaffected.
     */
    public record DispatchRequest(@NotNull Long deviceId, @NotNull Long driverId,
                                  @NotBlank @Size(max = 150) String title,
                                  @JsonAlias("fromAddress") @Schema(description = "From (pickup) address; alias fromAddress")
                                  @Size(max = 300) String origin,
                                  @JsonAlias("toAddress") @Schema(description = "To (destination) address; alias toAddress")
                                  @Size(max = 300) String destination,
                                  @Size(max = 1000) String routeNotes, @Size(max = 1000) String instructions,
                                  Instant reportingTime, @NotNull Instant scheduledStart, @NotNull Instant scheduledEnd,
                                  @JsonAlias("pickupLat") @DecimalMin("-90") @DecimalMax("90") Double originLat,
                                  @JsonAlias("pickupLon") @DecimalMin("-180") @DecimalMax("180") Double originLon,
                                  @Min(20) @Max(5000) Integer originRadiusM,
                                  @DecimalMin("-90") @DecimalMax("90") Double destinationLat,
                                  @DecimalMin("-180") @DecimalMax("180") Double destinationLon,
                                  @Min(20) @Max(5000) Integer destinationRadiusM,
                                  @JsonAlias("pickupPlaceId") @Schema(description = "Google Place ID of the From address; alias pickupPlaceId")
                                  @Size(max = 300) String originPlaceId,
                                  @Schema(description = "Google Place ID of the To address")
                                  @Size(max = 300) String destinationPlaceId,
                                  @Size(max = MAX_WAYPOINTS) List<@Valid @NotNull Waypoint> waypoints,
                                  @Size(max = 100_000) String routePolyline,
                                  @PositiveOrZero Integer estimatedDistanceM, @PositiveOrZero Integer estimatedDurationS,
                                  @Min(10) @Max(3600) Integer destinationDwellSeconds) {
    }

    public record ReasonRequest(@Size(max = 500) String reason) {
    }

    public record SwapRequest(Long toDriverId, @Size(max = 500) String reason) {
    }

    public record DecisionRequest(Long toDriverId, @Size(max = 500) String note) {
    }

    /** One rule evaluated for a dispatch; failed BLOCKING checks prevent the operation. */
    public record Check(String code, boolean passed, String severity, String message, Long relatedId) {
    }

    public record CheckResultDto(boolean ok, List<Check> conflicts) {
    }

    public record VerificationDto(long dispatchId, String status, boolean ready, List<Check> checks) {
    }

    public record ConflictDto(long dispatchId, String title, long driverId, String driverName, long deviceId,
                              String deviceName, Instant scheduledStart, Instant scheduledEnd, List<Check> conflicts) {
    }

    private final DispatchRepository dispatches;
    private final DriverRepository drivers;
    private final NotificationService notifications;
    private final AuditService audit;
    private final ObjectMapper mapper;
    private final WorkforceRepository shifts;
    private final JourneyService journeys;

    public DispatchService(DispatchRepository dispatches, DriverRepository drivers, NotificationService notifications,
                           AuditService audit, ObjectMapper mapper, WorkforceRepository shifts, JourneyService journeys) {
        this.shifts = shifts;
        this.journeys = journeys;
        this.dispatches = dispatches;
        this.drivers = drivers;
        this.notifications = notifications;
        this.audit = audit;
        this.mapper = mapper;
    }

    // ---- owner side ---------------------------------------------------------------------------------

    /** Dispatches overlapping [from, to) (default today .. +7 days, at most 92 days). */
    @Transactional(readOnly = true)
    public Page<Row> list(long tenantId, Instant from, Instant to, List<String> statuses, Long driverId, Long deviceId,
                          int pageNumber, int pageSize) {
        return list(tenantId, from, to, statuses, driverId, deviceId, null, pageNumber, pageSize);
    }

    /**
     * Dispatches overlapping [from, to) (default today .. +7 days, at most 92 days); with shiftId, the dispatches
     * started in that shift (the period then defaults to the 92 days before tomorrow).
     */
    @Transactional(readOnly = true)
    public Page<Row> list(long tenantId, Instant from, Instant to, List<String> statuses, Long driverId, Long deviceId,
                          Long shiftId, int pageNumber, int pageSize) {
        Instant today = TimeRanges.startOf(TimeRanges.todayUtc());
        Instant start = from != null ? from : shiftId != null ? today.minus(Duration.ofDays(90)) : today;
        Instant end = to != null ? to : shiftId != null && from == null ? today.plus(Duration.ofDays(2))
                : start.plus(Duration.ofDays(7));
        TimeRanges.Range range = TimeRanges.of(start, end, Duration.ofDays(7), Duration.ofDays(92));
        return dispatches.search(tenantId, range.from(), range.to(), statuses, driverId, deviceId, shiftId, pageNumber,
                pageSize);
    }

    @Transactional(readOnly = true)
    public Row get(long tenantId, long id) {
        return load(tenantId, id);
    }

    /** Evaluates a proposed dispatch without saving it. */
    @Transactional(readOnly = true)
    public CheckResultDto check(long tenantId, DispatchRequest req, Long excludeId) {
        validate(req);
        List<Check> failed = evaluate(tenantId, req.driverId(), req.deviceId(), Times.millis(req.scheduledStart()),
                Times.millis(req.scheduledEnd()), excludeId).stream().filter(c -> !c.passed()).toList();
        return new CheckResultDto(failed.stream().noneMatch(c -> BLOCKING.equals(c.severity())), failed);
    }

    @Transactional
    public Row create(AuthPrincipal actor, DispatchRequest req) {
        long tenantId = actor.tenantId();
        requireNoBlocking(check(tenantId, req, null));
        long id = dispatches.insert(tenantId, actor.userId(), values(req));
        Row row = load(tenantId, id);
        notifyDriver(row, "New trip assigned: " + row.title(), "Starts " + row.scheduledStart() + " with " + row.deviceName());
        audit.record(tenantId, actor.userId(), "DISPATCH_CREATE", "DISPATCH", id, null,
                Map.of("driverId", req.driverId(), "deviceId", req.deviceId(), "start", row.scheduledStart().toString()));
        return row;
    }

    @Transactional
    public Row update(AuthPrincipal actor, long id, DispatchRequest req) {
        long tenantId = actor.tenantId();
        Row before = load(tenantId, id);
        if (!EDITABLE.contains(before.status())) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "A dispatch that is " + before.status() + " cannot be edited");
        }
        requireNoBlocking(check(tenantId, req, id));
        dispatches.update(tenantId, id, values(req));
        dispatches.unlinkTrips(tenantId, id); // not started yet: GPS trips are linked again after the new start
        if (before.driverId() != req.driverId()) {
            dispatches.cancelPendingSwaps(tenantId, id);
            notifyDriver(before, "Trip unassigned: " + before.title(), "You are no longer assigned to this trip");
        }
        Row row = load(tenantId, id);
        notifyDriver(row, "Trip updated: " + row.title(), "Starts " + row.scheduledStart() + " with " + row.deviceName());
        audit.record(tenantId, actor.userId(), "DISPATCH_UPDATE", "DISPATCH", id,
                Map.of("driverId", before.driverId(), "start", before.scheduledStart().toString()),
                Map.of("driverId", req.driverId(), "start", row.scheduledStart().toString()));
        return row;
    }

    @Transactional
    public Row cancel(AuthPrincipal actor, long id, String reason) {
        long tenantId = actor.tenantId();
        Row before = load(tenantId, id);
        move(before, EDITABLE, "CANCELLED", null, "cancel_reason", reason);
        dispatches.cancelPendingSwaps(tenantId, id);
        notifyDriver(before, "Trip cancelled: " + before.title(), reason);
        audit.record(tenantId, actor.userId(), "DISPATCH_CANCEL", "DISPATCH", id, Map.of("status", before.status()),
                Map.of("status", "CANCELLED"));
        return load(tenantId, id);
    }

    /** Dispatch Verification: every rule for the dispatch, including acceptance, checklist and vehicle connectivity. */
    @Transactional(readOnly = true)
    public VerificationDto verify(long tenantId, long id) {
        Row d = load(tenantId, id);
        List<Check> checks = new ArrayList<>(evaluate(tenantId, d.driverId(), d.deviceId(), d.scheduledStart(),
                d.scheduledEnd(), d.id()));
        boolean accepted = Set.of("ACCEPTED", "IN_PROGRESS", "COMPLETED").contains(d.status());
        checks.add(new Check("DRIVER_ACCEPTED", accepted, WARNING,
                accepted ? "The driver accepted the trip" : "The driver has not accepted the trip (" + d.status() + ")", null));
        ChecklistRef checklist = dispatches.latestChecklist(tenantId, d.id(), d.driverId(), d.deviceId(),
                d.scheduledStart().minus(Duration.ofHours(12))).orElse(null);
        if (checklist == null) {
            checks.add(new Check("READINESS_CHECKLIST", false, WARNING, "No readiness checklist submitted for this trip", null));
        } else {
            boolean criticalFailed = criticalFailed(checklist.items());
            checks.add(new Check("READINESS_CHECKLIST", checklist.allPassed(), criticalFailed ? BLOCKING : WARNING,
                    checklist.allPassed() ? "Readiness checklist passed at " + checklist.submittedAt()
                            : checklist.failedCount() + " readiness checklist item(s) failed"
                            + (criticalFailed ? ", including critical items" : ""), checklist.id()));
        }
        VehicleRef v = dispatches.vehicle(tenantId, d.deviceId()).orElse(null);
        boolean online = v != null && v.statusCode() != null && ONLINE.contains(v.statusCode());
        checks.add(new Check("VEHICLE_ONLINE", online, WARNING, online ? "The vehicle device is online"
                : "The vehicle device is offline or has never reported" + (v != null && v.lastReceivedAt() != null
                ? " (last data " + v.lastReceivedAt() + ")" : ""), d.deviceId()));
        boolean ready = !"CANCELLED".equals(d.status()) && !"DECLINED".equals(d.status())
                && checks.stream().noneMatch(c -> !c.passed() && BLOCKING.equals(c.severity()));
        return new VerificationDto(d.id(), d.status(), ready, checks);
    }

    /** Driver Conflict Detection: open dispatches in [from, to) (default next 7 days) that fail at least one rule. */
    @Transactional(readOnly = true)
    public List<ConflictDto> conflicts(long tenantId, Instant from, Instant to) {
        Page<Row> open = list(tenantId, from, to, DispatchRepository.OPEN, null, null, 1, 500);
        List<ConflictDto> result = new ArrayList<>();
        for (Row d : open.getContent()) {
            List<Check> failed = evaluate(tenantId, d.driverId(), d.deviceId(), d.scheduledStart(), d.scheduledEnd(), d.id())
                    .stream().filter(c -> !c.passed()).toList();
            if (!failed.isEmpty()) {
                result.add(new ConflictDto(d.id(), d.title(), d.driverId(), d.driverName(), d.deviceId(), d.deviceName(),
                        d.scheduledStart(), d.scheduledEnd(), failed));
            }
        }
        return result;
    }

    // ---- swap requests ------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public Page<SwapRow> swaps(long tenantId, String status, Long driverId, int pageNumber, int pageSize) {
        return dispatches.searchSwaps(tenantId, Rows.trimToNull(status), driverId, pageNumber, pageSize);
    }

    /** Requests replacing the dispatch's driver; {@code toDriverId} may be left for the approver to choose. */
    @Transactional
    public SwapRow requestSwap(AuthPrincipal actor, long dispatchId, SwapRequest req) {
        long tenantId = actor.tenantId();
        Row d = load(tenantId, dispatchId);
        if (!EDITABLE.contains(d.status())) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "A dispatch that is " + d.status() + " cannot be reassigned");
        }
        if (d.pendingSwapRequestId() != null) {
            throw new ApiException(ErrorCode.DUPLICATE, "A swap request is already pending for this dispatch");
        }
        if (req.toDriverId() != null) {
            if (req.toDriverId() == d.driverId()) {
                throw new ApiException(ErrorCode.INVALID_VALUE, "toDriverId is already the assigned driver");
            }
            activeDriver(tenantId, req.toDriverId());
        }
        long id = dispatches.insertSwap(tenantId, dispatchId, d.driverId(), req.toDriverId(),
                Rows.trimToNull(req.reason()), actor.userId());
        audit.record(tenantId, actor.userId(), "SWAP_REQUEST", "DISPATCH", dispatchId, null,
                Map.of("swapRequestId", id, "toDriverId", String.valueOf(req.toDriverId())));
        return dispatches.findSwap(tenantId, id).orElseThrow();
    }

    /** Approves a pending swap: the new driver must pass all BLOCKING rules for the dispatch. */
    @Transactional
    public SwapRow approveSwap(AuthPrincipal actor, long swapId, DecisionRequest req) {
        long tenantId = actor.tenantId();
        SwapRow swap = pendingSwap(tenantId, swapId);
        Long target = req.toDriverId() != null ? req.toDriverId() : swap.toDriverId();
        if (target == null) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "toDriverId is required: the request does not name a replacement");
        }
        if (target == swap.fromDriverId()) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "The replacement must be a different driver");
        }
        Row d = load(tenantId, swap.dispatchId());
        if (!EDITABLE.contains(d.status())) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "A dispatch that is " + d.status() + " cannot be reassigned");
        }
        List<Check> failed = evaluate(tenantId, target, d.deviceId(), d.scheduledStart(), d.scheduledEnd(), d.id())
                .stream().filter(c -> !c.passed()).toList();
        requireNoBlocking(new CheckResultDto(failed.stream().noneMatch(c -> BLOCKING.equals(c.severity())), failed));
        if (!dispatches.decideSwap(tenantId, swapId, "APPROVED", target, actor.userId(), Rows.trimToNull(req.note()))) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "The swap request is no longer pending");
        }
        dispatches.reassign(tenantId, d.id(), target);
        notifyDriver(d, "Trip reassigned: " + d.title(), "Your swap request was approved; you are no longer assigned");
        Row updated = load(tenantId, d.id());
        notifyDriver(updated, "New trip assigned: " + updated.title(), "Starts " + updated.scheduledStart()
                + " with " + updated.deviceName());
        if (swap.requestedBy() != null && !Objects.equals(swap.requestedBy(), d.driverUserId())) {
            notifications.notify(tenantId, swap.requestedBy(), NotificationService.TYPE_SWAP, 3,
                    "Swap approved: " + d.title(), "Reassigned to " + updated.driverName(), "DISPATCH", d.id());
        }
        audit.record(tenantId, actor.userId(), "SWAP_APPROVE", "DISPATCH", d.id(), Map.of("driverId", d.driverId()),
                Map.of("driverId", target, "swapRequestId", swapId));
        return dispatches.findSwap(tenantId, swapId).orElseThrow();
    }

    @Transactional
    public SwapRow rejectSwap(AuthPrincipal actor, long swapId, String note) {
        long tenantId = actor.tenantId();
        SwapRow swap = pendingSwap(tenantId, swapId);
        if (!dispatches.decideSwap(tenantId, swapId, "REJECTED", null, actor.userId(), Rows.trimToNull(note))) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "The swap request is no longer pending");
        }
        notifications.notify(tenantId, swap.requestedBy(), NotificationService.TYPE_SWAP, 3,
                "Swap rejected: " + swap.dispatchTitle(), note, "DISPATCH", swap.dispatchId());
        audit.record(tenantId, actor.userId(), "SWAP_REJECT", "DISPATCH", swap.dispatchId(), null, Map.of("swapRequestId", swapId));
        return dispatches.findSwap(tenantId, swapId).orElseThrow();
    }

    // ---- driver side (called by the driver app with the caller's own driver id) --------------------

    @Transactional(readOnly = true)
    public Page<Row> forDriver(long tenantId, long driverId, Instant from, Instant to, List<String> statuses,
                               int pageNumber, int pageSize) {
        return list(tenantId, from, to, statuses, driverId, null, null, pageNumber, pageSize);
    }

    @Transactional(readOnly = true)
    public Page<Row> forDriver(long tenantId, long driverId, Instant from, Instant to, List<String> statuses,
                               Long shiftId, int pageNumber, int pageSize) {
        return list(tenantId, from, to, statuses, driverId, null, shiftId, pageNumber, pageSize);
    }

    @Transactional(readOnly = true)
    public Row getForDriver(long tenantId, long driverId, long id) {
        return own(tenantId, driverId, id);
    }

    /** A dispatch GPS already started (never accepted) only records the response time and stays IN_PROGRESS. */
    @Transactional
    public Row accept(AuthPrincipal actor, long driverId, long id) {
        Row d = own(actor.tenantId(), driverId, id);
        if (gpsStarted(d) && d.respondedAt() == null) {
            dispatches.recordLateAcceptance(actor.tenantId(), id);
            return load(actor.tenantId(), id);
        }
        move(d, Set.of("ASSIGNED"), "ACCEPTED", "responded_at", null, null);
        notifyCreator(d, "Trip accepted: " + d.title(), d.driverName() + " accepted the trip");
        return load(actor.tenantId(), id);
    }

    @Transactional
    public Row decline(AuthPrincipal actor, long driverId, long id, String reason) {
        Row d = own(actor.tenantId(), driverId, id);
        move(d, Set.of("ASSIGNED", "ACCEPTED"), "DECLINED", "responded_at", "decline_reason", reason);
        notifyCreator(d, "Trip declined: " + d.title(), d.driverName() + " declined" + (reason == null ? "" : ": " + reason));
        return load(actor.tenantId(), id);
    }

    /**
     * Driver Start Trip: ACCEPTED -> IN_PROGRESS (started_at, driver_started_at = the start of reporting coverage,
     * start_method MANUAL), linked to the driver's open shift. Needs an open shift, and no other dispatch of the driver
     * in progress. A vendor trip already running on the vehicle (the driver started late) is associated at once as a
     * PARTIAL segment counted from now. On a dispatch an earlier version auto-started from GPS, only
     * driver_started_at is recorded (once).
     */
    @Transactional
    public Row start(AuthPrincipal actor, long driverId, long id) {
        Row d = own(actor.tenantId(), driverId, id);
        Instant now = Times.now();
        ShiftRow shift = shifts.openShift(d.tenantId(), driverId).orElseThrow(() -> new ApiException(
                ErrorCode.OPERATION_NOT_ALLOWED, "Start your shift before starting a trip"));
        if (gpsStarted(d)) {
            dispatches.attachShift(d.tenantId(), id, shift.id());
            if (dispatches.recordDriverStart(d.tenantId(), id, now)) {
                audit.record(d.tenantId(), actor.userId(), "DISPATCH_DRIVER_START", "DISPATCH", id, null,
                        Map.of("driverStartedAt", now.toString(), "startMethod", "GPS_AUTO"));
            }
            return load(d.tenantId(), id);
        }
        List<Row> running = dispatches.inProgressOfDriver(d.tenantId(), driverId).stream()
                .filter(x -> x.id() != id).toList();
        if (!running.isEmpty()) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "Complete trip #" + running.get(0).id() + " "
                    + running.get(0).title() + " before starting another one");
        }
        move(d, Set.of("ACCEPTED"), "IN_PROGRESS", "started_at", null, null);
        dispatches.recordDriverStart(d.tenantId(), id, now);
        dispatches.attachShift(d.tenantId(), id, shift.id());
        Row started = load(d.tenantId(), id);
        JourneyService.Association a = journeys.associate(started, now);
        audit.record(d.tenantId(), actor.userId(), "DISPATCH_DRIVER_START", "DISPATCH", id, Map.of("status", d.status()),
                Map.of("status", "IN_PROGRESS", "shiftId", shift.id(), "tripSegments", a.segments()));
        notifyCreator(d, "Trip started: " + d.title(), d.driverName() + " started the trip");
        return load(d.tenantId(), id);
    }

    /**
     * Driver Complete Trip: IN_PROGRESS -> COMPLETED (completed_at, driver_completed_at, completion_method MANUAL). The
     * only way a dispatch is completed: with or without a GPS-detected arrival (GPS may be unavailable), and it never
     * ends the shift. After a detected arrival, arrivalStatus becomes CONFIRMED. On a dispatch an earlier version
     * auto-completed from GPS, only driver_completed_at is recorded (once).
     */
    @Transactional
    public Row complete(AuthPrincipal actor, long driverId, long id) {
        Row d = own(actor.tenantId(), driverId, id);
        Instant now = Times.now();
        if ("COMPLETED".equals(d.status()) && "GPS_AUTO".equals(d.completionMethod())) {
            if (dispatches.recordDriverCompletion(d.tenantId(), id, now)) {
                audit.record(d.tenantId(), actor.userId(), "DISPATCH_DRIVER_COMPLETE", "DISPATCH", id, null,
                        Map.of("driverCompletedAt", now.toString(), "completionMethod", "GPS_AUTO"));
            }
            return load(d.tenantId(), id);
        }
        move(d, Set.of("IN_PROGRESS"), "COMPLETED", "completed_at", null, null);
        dispatches.recordDriverCompletion(d.tenantId(), id, now);
        boolean confirmed = dispatches.confirmArrival(d.tenantId(), id);
        journeys.associate(load(d.tenantId(), id), now);
        audit.record(d.tenantId(), actor.userId(), "DISPATCH_DRIVER_COMPLETE", "DISPATCH", id,
                Map.of("status", d.status(), "arrivalStatus", String.valueOf(d.arrivalStatus())),
                Map.of("status", "COMPLETED", "arrivalConfirmed", confirmed));
        notifyCreator(d, "Trip completed: " + d.title(), d.driverName() + " completed the trip");
        return load(d.tenantId(), id);
    }

    /**
     * The driver answers Not yet to a detected arrival: the dispatch stays IN_PROGRESS, arrivalStatus NOT_YET, and
     * the driver is asked again only after the vehicle leaves the destination and arrives again.
     */
    @Transactional
    public Row arrivalNotYet(AuthPrincipal actor, long driverId, long id) {
        Row d = own(actor.tenantId(), driverId, id);
        if (!dispatches.arrivalNotYet(d.tenantId(), id)) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "No detected arrival is waiting for an answer"
                    + " (status " + d.status() + ", arrivalStatus " + d.arrivalStatus() + ")");
        }
        audit.record(d.tenantId(), actor.userId(), "DISPATCH_ARRIVAL_NOT_YET", "DISPATCH", id,
                Map.of("arrivalStatus", "DETECTED"), Map.of("arrivalStatus", "NOT_YET"));
        return load(d.tenantId(), id);
    }

    /** Started by GPS and not finished or cancelled since. */
    private static boolean gpsStarted(Row d) {
        return "GPS_AUTO".equals(d.startMethod()) && Set.of("IN_PROGRESS", "COMPLETED").contains(d.status());
    }

    // ---- rules --------------------------------------------------------------------------------------

    /** Evaluates every rule for the driver / vehicle / period; returns passed and failed checks. */
    List<Check> evaluate(long tenantId, long driverId, long deviceId, Instant start, Instant end, Long excludeId) {
        List<Check> checks = new ArrayList<>();
        DriverRepository.Row driver = drivers.findActive(tenantId, driverId)
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_REFERENCE, "Unknown driver"));
        VehicleRef vehicle = dispatches.vehicle(tenantId, deviceId)
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_REFERENCE, "Unknown vehicle (device)"));
        LocalDate startDay = LocalDate.ofInstant(start, ZoneOffset.UTC);
        LocalDate endDay = LocalDate.ofInstant(end.minusMillis(1), ZoneOffset.UTC);

        boolean active = "ACTIVE".equals(driver.status());
        checks.add(new Check("DRIVER_ACTIVE", active, BLOCKING, active ? "Driver is active" : "Driver is inactive", driverId));

        DriverService.LicenceDto licence = DriverService.licence(driver);
        boolean hasLicence = licence.number() != null;
        checks.add(new Check("LICENCE_PRESENT", hasLicence, WARNING,
                hasLicence ? "Licence number on file" : "No licence number on file", driverId));
        if (licence.expiresOn() != null) {
            boolean valid = !licence.expiresOn().isBefore(endDay);
            checks.add(new Check("LICENCE_VALID", valid, BLOCKING, valid ? "Licence valid until " + licence.expiresOn()
                    : "Licence expires " + licence.expiresOn() + ", before the trip ends", driverId));
            boolean comfortable = !licence.expiresOn().isBefore(endDay.plusDays(DriverService.LICENCE_WARNING_DAYS));
            if (valid) {
                checks.add(new Check("LICENCE_EXPIRING", comfortable, WARNING, comfortable
                        ? "Licence not expiring soon" : "Licence expires within " + DriverService.LICENCE_WARNING_DAYS
                        + " days (" + licence.expiresOn() + ")", driverId));
            }
        }

        List<LeaveRef> leave = dispatches.leaveOverlapping(tenantId, driverId, startDay, endDay);
        LeaveRef approved = leave.stream().filter(l -> "APPROVED".equals(l.status())).findFirst().orElse(null);
        checks.add(new Check("DRIVER_ON_LEAVE", approved == null, BLOCKING, approved == null ? "No approved leave"
                : "Driver is on approved " + approved.leaveType() + " leave " + approved.startDate() + " to "
                + approved.endDate(), approved == null ? null : approved.id()));
        LeaveRef pending = leave.stream().filter(l -> "PENDING".equals(l.status())).findFirst().orElse(null);
        checks.add(new Check("LEAVE_PENDING", pending == null, WARNING, pending == null ? "No pending leave request"
                : "Driver has a pending leave request " + pending.startDate() + " to " + pending.endDate(),
                pending == null ? null : pending.id()));

        List<Row> driverOverlap = dispatches.overlapping(tenantId, driverId, null, start, end, excludeId);
        checks.add(new Check("DRIVER_DOUBLE_BOOKED", driverOverlap.isEmpty(), BLOCKING, driverOverlap.isEmpty()
                ? "Driver has no overlapping trip" : "Driver already has " + describe(driverOverlap),
                driverOverlap.isEmpty() ? null : driverOverlap.get(0).id()));
        List<Row> vehicleOverlap = dispatches.overlapping(tenantId, null, deviceId, start, end, excludeId);
        checks.add(new Check("VEHICLE_DOUBLE_BOOKED", vehicleOverlap.isEmpty(), BLOCKING, vehicleOverlap.isEmpty()
                ? "Vehicle has no overlapping trip" : "Vehicle already has " + describe(vehicleOverlap),
                vehicleOverlap.isEmpty() ? null : vehicleOverlap.get(0).id()));

        long scheduled = dispatches.scheduledSecondsOnDay(tenantId, driverId, startDay, excludeId)
                + Duration.between(start, end).getSeconds();
        boolean withinDuty = scheduled <= MAX_DAILY_DUTY.getSeconds();
        checks.add(new Check("LONG_DUTY", withinDuty, WARNING, String.format("%.1f h scheduled on %s (limit %d h)",
                scheduled / 3600.0, startDay, MAX_DAILY_DUTY.toHours()), driverId));

        Long assigned = dispatches.assignedDriver(tenantId, deviceId, start).orElse(null);
        boolean sameDriver = assigned == null || assigned == driverId;
        checks.add(new Check("VEHICLE_ASSIGNED_TO_OTHER_DRIVER", sameDriver, WARNING, sameDriver
                ? "Vehicle not assigned to another driver" : "Vehicle is assigned to another driver at the trip start",
                assigned));

        boolean serviceOk = vehicle.expiresAt() == null || vehicle.expiresAt().isAfter(end);
        checks.add(new Check("VEHICLE_SERVICE_ACTIVE", serviceOk, BLOCKING, serviceOk ? "Device service active"
                : "Device service expires " + vehicle.expiresAt() + ", before the trip ends", deviceId));
        boolean insuranceOk = vehicle.insuranceDueAt() == null || vehicle.insuranceDueAt().isAfter(end);
        checks.add(new Check("VEHICLE_INSURANCE", insuranceOk, WARNING, insuranceOk ? "Insurance not due"
                : "Insurance due " + vehicle.insuranceDueAt(), deviceId));
        boolean maintenanceOk = vehicle.maintenanceDueAt() == null || vehicle.maintenanceDueAt().isAfter(end);
        checks.add(new Check("VEHICLE_MAINTENANCE", maintenanceOk, WARNING, maintenanceOk ? "Maintenance not due"
                : "Maintenance due " + vehicle.maintenanceDueAt(), deviceId));
        return checks;
    }

    private boolean criticalFailed(String items) {
        try {
            for (JsonNode item : mapper.readTree(items == null ? "[]" : items)) {
                if (item.path("critical").asBoolean() && !item.path("passed").asBoolean(true)) {
                    return true;
                }
            }
            return false;
        } catch (JsonProcessingException e) {
            return true; // unreadable checklist: treat as not ready
        }
    }

    private static String describe(List<Row> rows) {
        return rows.stream().map(r -> "#" + r.id() + " " + r.title() + " (" + r.scheduledStart() + " - " + r.scheduledEnd() + ")")
                .collect(Collectors.joining(", "));
    }

    private static void requireNoBlocking(CheckResultDto result) {
        if (!result.ok()) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "Dispatch conflicts: " + result.conflicts().stream()
                    .filter(c -> BLOCKING.equals(c.severity())).map(c -> c.code() + " - " + c.message())
                    .collect(Collectors.joining("; ")));
        }
    }

    private static void validate(DispatchRequest req) {
        if (!req.scheduledEnd().isAfter(req.scheduledStart())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "scheduledEnd must be after scheduledStart");
        }
        if (Duration.between(req.scheduledStart(), req.scheduledEnd()).compareTo(MAX_DISPATCH) > 0) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "A dispatch may last at most 3 days");
        }
        if (req.reportingTime() != null && req.reportingTime().isAfter(req.scheduledStart())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "reportingTime must not be after scheduledStart");
        }
        if ((req.originLat() == null) != (req.originLon() == null)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "originLat and originLon must be given together");
        }
        if ((req.destinationLat() == null) != (req.destinationLon() == null)) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "destinationLat and destinationLon must be given together");
        }
        if (req.waypoints() != null && req.waypoints().size() > MAX_WAYPOINTS) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "At most " + MAX_WAYPOINTS + " waypoints");
        }
    }

    private void move(Row d, Set<String> from, String to, String column, String reasonColumn, String reason) {
        if (!dispatches.transition(d.tenantId(), d.id(), from, to, column, reasonColumn, Rows.trimToNull(reason))) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "The dispatch is " + d.status()
                    + "; this action needs status " + String.join(" or ", from.stream().sorted().toList()));
        }
    }

    private Row load(long tenantId, long id) {
        return dispatches.find(tenantId, id).orElseThrow(() -> ApiException.notFound("Dispatch"));
    }

    private Row own(long tenantId, long driverId, long id) {
        return dispatches.find(tenantId, id).filter(d -> d.driverId() == driverId)
                .orElseThrow(() -> ApiException.notFound("Dispatch"));
    }

    private SwapRow pendingSwap(long tenantId, long id) {
        SwapRow swap = dispatches.findSwap(tenantId, id).orElseThrow(() -> ApiException.notFound("Swap request"));
        if (!"PENDING".equals(swap.status())) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "The swap request is " + swap.status());
        }
        return swap;
    }

    private void activeDriver(long tenantId, long driverId) {
        drivers.findActive(tenantId, driverId).filter(r -> "ACTIVE".equals(r.status()))
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_REFERENCE, "Unknown or inactive driver"));
    }

    private void notifyDriver(Row d, String title, String body) {
        notifications.notify(d.tenantId(), d.driverUserId(), NotificationService.TYPE_DISPATCH, 3, title, body, "DISPATCH", d.id());
    }

    private void notifyCreator(Row d, String title, String body) {
        notifications.notify(d.tenantId(), d.createdBy(), NotificationService.TYPE_DISPATCH, 3, title, body, "DISPATCH", d.id());
    }

    private static Values values(DispatchRequest r) {
        return new Values(r.deviceId(), r.driverId(), r.title().trim(), Rows.trimToNull(r.origin()),
                Rows.trimToNull(r.destination()), Rows.trimToNull(r.routeNotes()), Rows.trimToNull(r.instructions()),
                Times.millis(r.reportingTime()), Times.millis(r.scheduledStart()), Times.millis(r.scheduledEnd()),
                r.originLat(), r.originLon(), r.originRadiusM(), r.destinationLat(), r.destinationLon(),
                r.destinationRadiusM(), Rows.trimToNull(r.originPlaceId()), Rows.trimToNull(r.destinationPlaceId()),
                DispatchRepository.waypointsJson(r.waypoints()), Rows.trimToNull(r.routePolyline()),
                r.estimatedDistanceM(), r.estimatedDurationS(), r.destinationDwellSeconds());
    }
}
