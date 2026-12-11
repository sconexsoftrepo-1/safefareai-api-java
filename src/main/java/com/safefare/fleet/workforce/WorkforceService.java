package com.safefare.fleet.workforce;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.asset.DeviceRepository;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.dispatch.DispatchRepository;
import com.safefare.fleet.driver.DriverRepository;
import com.safefare.fleet.journey.JourneyRepository;
import com.safefare.fleet.notification.NotificationService;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.workforce.WorkforceRepository.ChecklistRow;
import com.safefare.fleet.workforce.WorkforceRepository.LeaveRow;
import com.safefare.fleet.workforce.WorkforceRepository.ShiftRow;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Driver Leave Request / Approval, Leave and Availability Overview, Shift Start and End, Current Shift and Working
 * Hours, and the Shift Readiness Checklist. Driver-facing methods take the caller's own driver id.
 */
@Service
public class WorkforceService {

    private static final int MAX_LEAVE_DAYS = 60;
    private static final Duration MAX_SHIFT_RANGE = Duration.ofDays(92);
    private static final Set<String> LEAVE_TYPES = Set.of("CASUAL", "SICK", "ANNUAL", "UNPAID", "OTHER");

    /** Readiness checklist template; {@code critical} items failing make the checklist BLOCKING for dispatch. */
    public record ChecklistItem(String key, String label, String category, boolean critical) {
    }

    public static final List<ChecklistItem> CHECKLIST = List.of(
            new ChecklistItem("FIT_TO_DRIVE", "I am rested, fit to drive and not under the influence", "DRIVER", true),
            new ChecklistItem("LICENCE_CARRIED", "Driving licence carried", "DRIVER", true),
            new ChecklistItem("TYRES", "Tyres inflated, no visible damage", "VEHICLE", true),
            new ChecklistItem("BRAKES", "Brakes working", "VEHICLE", true),
            new ChecklistItem("LIGHTS", "Head, brake and indicator lights working", "VEHICLE", true),
            new ChecklistItem("MIRRORS_WIPERS", "Mirrors and wipers clean and working", "VEHICLE", false),
            new ChecklistItem("FUEL", "Enough fuel / charge for the trip", "VEHICLE", false),
            new ChecklistItem("CAMERA_DEVICE", "Dashcam / tracking device powered and unobstructed", "SAFETY", true),
            new ChecklistItem("FIRST_AID", "First-aid kit present", "SAFETY", false),
            new ChecklistItem("FIRE_EXTINGUISHER", "Fire extinguisher present and charged", "SAFETY", false),
            new ChecklistItem("DOCUMENTS", "Vehicle registration, insurance and permits on board", "DOCUMENTS", false),
            new ChecklistItem("CLEANLINESS", "Passenger area clean, seat belts working", "VEHICLE", false));

    public record LeaveDto(long id, long driverId, String driverName, @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"CASUAL", "SICK", "ANNUAL", "UNPAID", "OTHER"}) String leaveType, LocalDate startDate,
                           LocalDate endDate, long days, String reason, @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"PENDING", "APPROVED", "REJECTED", "CANCELLED"}) String status, Long requestedBy, Long decidedBy,
                           String decidedByName, Instant decidedAt, String decisionNote, Instant createdAt,
                           List<Long> affectedDispatchIds) {
    }

    public record LeaveRequest(Long driverId, @NotBlank @Pattern(regexp = "CASUAL|SICK|ANNUAL|UNPAID|OTHER") String leaveType,
                               @NotNull LocalDate startDate, @NotNull LocalDate endDate, @Size(max = 500) String reason) {
    }

    public record DecisionRequest(@Size(max = 500) String note) {
    }

    /**
     * A driver shift (working period); it holds the dispatches started in it. dispatches, activeDispatchId and
     * activeVendorTrip are filled for the current shift, the shift start response and the journey detail.
     */
    public record ShiftDto(long id, long driverId, String driverName, Long deviceId, String deviceName, Instant startedAt,
                           Instant endedAt, boolean open, long durationSeconds, Double startLat, Double startLon,
                           Double endLat, Double endLon, BigDecimal startOdometerKm, BigDecimal endOdometerKm,
                           BigDecimal distanceKm, String note, List<ShiftDispatchDto> dispatches, Long activeDispatchId,
                           ActiveVendorTripDto activeVendorTrip) {
    }

    /** A dispatch started in the shift. */
    public record ShiftDispatchDto(long id, String title, String origin, String destination,
                                   @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"IN_PROGRESS", "COMPLETED"}) String status,
                                   Instant startedAt, Instant completedAt, String arrivalStatus) {
    }

    /**
     * The shift vehicle's vendor trip that is still running: the vehicle was already moving (the driver started the
     * shift late). The trip keeps its own start time; when the driver starts a dispatch it is associated as a
     * partial segment counted only from that moment. startedBeforeShift: it began before the shift started.
     */
    public record ActiveVendorTripDto(long tripId, Instant startTime, boolean startedBeforeShift) {
    }

    public record ShiftStartRequest(Long deviceId,
                                    @DecimalMin("-90") @DecimalMax("90") Double lat,
                                    @DecimalMin("-180") @DecimalMax("180") Double lon,
                                    @PositiveOrZero BigDecimal odometerKm, @Size(max = 500) String note) {
    }

    public record ShiftEndRequest(@DecimalMin("-90") @DecimalMax("90") Double lat,
                                  @DecimalMin("-180") @DecimalMax("180") Double lon,
                                  @PositiveOrZero BigDecimal odometerKm, @Size(max = 500) String note) {
    }

    public record WorkSummary(Instant from, Instant to, int shiftCount, long totalSeconds, double totalHours,
                              long averageSeconds, long longestSeconds) {
    }

    public record ShiftHistoryDto(WorkSummary summary, ShiftDto current, List<ShiftDto> shifts) {
    }

    public record ItemResult(@NotBlank String key, @NotNull Boolean passed, @Size(max = 300) String note) {
    }

    public record ChecklistRequest(Long deviceId, Long dispatchId, @NotEmpty @Valid List<ItemResult> items,
                                   @Size(max = 500) String note) {
    }

    public record ChecklistItemDto(String key, String label, String category, boolean critical, boolean passed, String note) {
    }

    public record ChecklistDto(long id, long driverId, String driverName, Long deviceId, String deviceName, Long dispatchId,
                               Long shiftId, boolean allPassed, int failedCount, boolean criticalFailed,
                               List<ChecklistItemDto> items, String note, Instant submittedAt) {
    }

    public record AvailabilityDto(long driverId, String name, String phone, @io.swagger.v3.oas.annotations.media.Schema(allowableValues = {"AVAILABLE", "ASSIGNED", "ON_SHIFT", "ON_TRIP", "ON_LEAVE"}) String status, String leaveType,
                                  boolean pendingLeave, boolean onShift, int dispatchesOnDay, double scheduledHours,
                                  int upcomingDispatches) {
    }

    public record AvailabilityOverviewDto(LocalDate date, Map<String, Long> counts, List<AvailabilityDto> drivers) {
    }

    private static final TypeReference<List<ChecklistItemDto>> ITEMS = new TypeReference<>() { };

    private final WorkforceRepository repo;
    private final DriverRepository drivers;
    private final DispatchRepository dispatches;
    private final DeviceRepository devices;
    private final NotificationService notifications;
    private final AuditService audit;
    private final ObjectMapper mapper;
    private final JourneyRepository journeys;

    public WorkforceService(WorkforceRepository repo, DriverRepository drivers, DispatchRepository dispatches,
                            DeviceRepository devices, NotificationService notifications, AuditService audit,
                            ObjectMapper mapper, JourneyRepository journeys) {
        this.journeys = journeys;
        this.repo = repo;
        this.drivers = drivers;
        this.dispatches = dispatches;
        this.devices = devices;
        this.notifications = notifications;
        this.audit = audit;
        this.mapper = mapper;
    }

    // ---- leave --------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public Page<LeaveDto> leave(long tenantId, String status, Long driverId, LocalDate from, LocalDate to,
                                int pageNumber, int pageSize) {
        return repo.searchLeave(tenantId, Rows.trimToNull(status), driverId, from, to, pageNumber, pageSize)
                .map(l -> leaveDto(tenantId, l));
    }

    /** Creates a PENDING leave request for {@code driverId} (the caller's own driver in the driver app). */
    @Transactional
    public LeaveDto requestLeave(AuthPrincipal actor, long driverId, LeaveRequest req) {
        long tenantId = actor.tenantId();
        activeDriver(tenantId, driverId);
        if (req.endDate().isBefore(req.startDate())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "endDate must not be before startDate");
        }
        if (ChronoUnit.DAYS.between(req.startDate(), req.endDate()) + 1 > MAX_LEAVE_DAYS) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "A leave request may cover at most " + MAX_LEAVE_DAYS + " days");
        }
        if (req.endDate().isBefore(TimeRanges.todayUtc())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "Leave cannot end in the past");
        }
        if (!LEAVE_TYPES.contains(req.leaveType())) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "Unknown leave type");
        }
        if (repo.leaveOverlaps(tenantId, driverId, req.startDate(), req.endDate())) {
            throw new ApiException(ErrorCode.DUPLICATE, "A pending or approved leave already covers part of these dates");
        }
        long id = repo.insertLeave(tenantId, driverId, req.leaveType(), req.startDate(), req.endDate(),
                Rows.trimToNull(req.reason()), actor.userId());
        audit.record(tenantId, actor.userId(), "LEAVE_REQUEST", "DRIVER", driverId, null,
                Map.of("leaveId", id, "from", req.startDate().toString(), "to", req.endDate().toString()));
        return leaveDto(tenantId, loadLeave(tenantId, id));
    }

    /** Approves a pending request; the response lists open dispatches on those days that need reassignment. */
    @Transactional
    public LeaveDto approveLeave(AuthPrincipal actor, long id, String note) {
        return decide(actor, id, List.of("PENDING"), "APPROVED", note);
    }

    @Transactional
    public LeaveDto rejectLeave(AuthPrincipal actor, long id, String note) {
        return decide(actor, id, List.of("PENDING"), "REJECTED", note);
    }

    /** The driver withdraws a pending request, or an approved one that has not started yet. */
    @Transactional
    public LeaveDto cancelLeave(AuthPrincipal actor, long driverId, long id) {
        long tenantId = actor.tenantId();
        LeaveRow l = loadLeave(tenantId, id);
        if (l.driverId() != driverId) {
            throw ApiException.notFound("Leave request");
        }
        if ("APPROVED".equals(l.status()) && !l.startDate().isAfter(TimeRanges.todayUtc())) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "Approved leave that has started cannot be cancelled");
        }
        if (!repo.decideLeave(tenantId, id, List.of("PENDING", "APPROVED"), "CANCELLED", null, null)) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "The leave request is " + l.status());
        }
        if (l.decidedBy() != null) {
            notifications.notify(tenantId, l.decidedBy(), NotificationService.TYPE_LEAVE, 4, "Leave cancelled: " + l.driverName(),
                    l.startDate() + " to " + l.endDate(), "LEAVE", id);
        }
        audit.record(tenantId, actor.userId(), "LEAVE_CANCEL", "DRIVER", driverId, Map.of("status", l.status()),
                Map.of("status", "CANCELLED", "leaveId", id));
        return leaveDto(tenantId, loadLeave(tenantId, id));
    }

    private LeaveDto decide(AuthPrincipal actor, long id, List<String> from, String to, String note) {
        long tenantId = actor.tenantId();
        LeaveRow l = loadLeave(tenantId, id);
        if (!repo.decideLeave(tenantId, id, from, to, actor.userId(), Rows.trimToNull(note))) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "The leave request is " + l.status());
        }
        notifications.notify(tenantId, l.driverUserId(), NotificationService.TYPE_LEAVE, 3,
                "Leave " + to.toLowerCase() + ": " + l.startDate() + " to " + l.endDate(), note, "LEAVE", id);
        audit.record(tenantId, actor.userId(), "LEAVE_" + to, "DRIVER", l.driverId(), Map.of("status", l.status()),
                Map.of("status", to, "leaveId", id));
        return leaveDto(tenantId, loadLeave(tenantId, id));
    }

    private LeaveDto leaveDto(long tenantId, LeaveRow l) {
        List<Long> affected = Set.of("PENDING", "APPROVED").contains(l.status())
                ? repo.dispatchesOnDays(tenantId, l.driverId(), l.startDate(), l.endDate()) : List.of();
        return new LeaveDto(l.id(), l.driverId(), l.driverName(), l.leaveType(), l.startDate(), l.endDate(),
                ChronoUnit.DAYS.between(l.startDate(), l.endDate()) + 1, l.reason(), l.status(), l.requestedBy(),
                l.decidedBy(), l.decidedByName(), l.decidedAt(), l.decisionNote(), l.createdAt(), affected);
    }

    private LeaveRow loadLeave(long tenantId, long id) {
        return repo.findLeave(tenantId, id).orElseThrow(() -> ApiException.notFound("Leave request"));
    }

    // ---- availability -------------------------------------------------------------------------------

    /**
     * Status per active driver on {@code date}: ON_LEAVE (approved leave), ON_TRIP (a dispatch in progress), ON_SHIFT
     * (shift started), ASSIGNED (dispatches that day) or AVAILABLE.
     */
    @Transactional(readOnly = true)
    public AvailabilityOverviewDto availability(long tenantId, LocalDate date) {
        LocalDate day = date == null ? TimeRanges.todayUtc() : date;
        boolean today = day.equals(TimeRanges.todayUtc());
        List<AvailabilityDto> rows = repo.availability(tenantId, day, Times.now()).stream().map(r -> {
            boolean onLeave = Rows.lng(r, "leave_id") != null;
            boolean onShift = today && Rows.lng(r, "open_shift_id") != null;
            boolean onTrip = today && Rows.count(r, "on_trip") > 0;
            int planned = Rows.count(r, "dispatches_today");
            String status = onLeave ? "ON_LEAVE" : onTrip ? "ON_TRIP" : onShift ? "ON_SHIFT" : planned > 0 ? "ASSIGNED" : "AVAILABLE";
            long seconds = Rows.lng(r, "scheduled_seconds") == null ? 0 : Rows.lng(r, "scheduled_seconds");
            return new AvailabilityDto(Rows.id(r, "id"), Rows.str(r, "name"), Rows.str(r, "phone"), status,
                    Rows.str(r, "leave_type"), Rows.count(r, "pending_leave") > 0, onShift, planned,
                    Math.round(seconds / 360.0) / 10.0, Rows.count(r, "upcoming"));
        }).toList();
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String s : List.of("AVAILABLE", "ASSIGNED", "ON_SHIFT", "ON_TRIP", "ON_LEAVE")) {
            counts.put(s, rows.stream().filter(a -> a.status().equals(s)).count());
        }
        counts.put("TOTAL", (long) rows.size());
        return new AvailabilityOverviewDto(day, counts, rows);
    }

    // ---- shifts -------------------------------------------------------------------------------------

    /**
     * Starts a shift; the vehicle defaults to the driver's current assignment. Never refused because the vehicle is
     * already on a vendor trip (the driver may start the shift late): the response reports that trip.
     */
    @Transactional
    public ShiftDto startShift(AuthPrincipal actor, long driverId, ShiftStartRequest req) {
        long tenantId = actor.tenantId();
        activeDriver(tenantId, driverId);
        if (repo.openShift(tenantId, driverId).isPresent()) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "A shift is already in progress; end it first");
        }
        Instant now = Times.now();
        Long deviceId = req.deviceId() != null ? req.deviceId()
                : drivers.currentOfDriver(tenantId, driverId, now).map(DriverRepository.AssignmentRow::deviceId).orElse(null);
        if (deviceId != null) {
            devices.findActive(tenantId, deviceId).orElseThrow(() -> ApiException.notFound("Device"));
        }
        long id = repo.startShift(tenantId, driverId, deviceId, now, req.lat(), req.lon(), req.odometerKm(),
                Rows.trimToNull(req.note()));
        audit.record(tenantId, actor.userId(), "SHIFT_START", "DRIVER", driverId, null, Map.of("shiftId", id));
        return detailed(tenantId, repo.findShift(tenantId, id).orElseThrow());
    }

    @Transactional
    public ShiftDto endShift(AuthPrincipal actor, long driverId, ShiftEndRequest req) {
        long tenantId = actor.tenantId();
        ShiftRow open = repo.openShift(tenantId, driverId)
                .orElseThrow(() -> new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "No shift in progress"));
        List<DispatchRepository.Row> running = dispatches.inProgressOfDriver(tenantId, driverId);
        if (!running.isEmpty()) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "Complete the trip in progress before ending the shift: "
                    + running.stream().map(d -> "#" + d.id() + " " + d.title()).collect(Collectors.joining(", ")));
        }
        if (req.odometerKm() != null && open.startOdometerKm() != null && req.odometerKm().compareTo(open.startOdometerKm()) < 0) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "odometerKm must not be below the shift start reading");
        }
        if (!repo.endShift(tenantId, open.id(), Times.now(), req.lat(), req.lon(), req.odometerKm(), Rows.trimToNull(req.note()))) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "The shift has already ended");
        }
        audit.record(tenantId, actor.userId(), "SHIFT_END", "DRIVER", driverId, null, Map.of("shiftId", open.id()));
        return detailed(tenantId, repo.findShift(tenantId, open.id()).orElseThrow());
    }

    /** The open shift with its dispatches and the vehicle's running vendor trip; null when none is open. */
    @Transactional(readOnly = true)
    public ShiftDto currentShift(long tenantId, long driverId) {
        return repo.openShift(tenantId, driverId).map(s -> detailed(tenantId, s)).orElse(null);
    }

    /** One shift with its dispatches (and, while open, the running vendor trip of its vehicle). */
    public ShiftDto detailed(long tenantId, ShiftRow s) {
        ShiftDto base = shiftDto(s);
        List<ShiftDispatchDto> started = dispatches.ofShift(tenantId, s.id()).stream()
                .map(d -> new ShiftDispatchDto(d.id(), d.title(), d.origin(), d.destination(), d.status(),
                        d.coverageStart(), d.coverageEnd(), d.arrivalStatus())).toList();
        Long active = started.stream().filter(d -> "IN_PROGRESS".equals(d.status())).map(ShiftDispatchDto::id)
                .findFirst().orElse(null);
        ActiveVendorTripDto trip = s.endedAt() != null || s.deviceId() == null ? null
                : journeys.activeTrip(tenantId, s.deviceId()).map(t -> new ActiveVendorTripDto(t.id(), t.start(),
                        t.start().isBefore(s.startedAt()))).orElse(null);
        return new ShiftDto(base.id(), base.driverId(), base.driverName(), base.deviceId(), base.deviceName(),
                base.startedAt(), base.endedAt(), base.open(), base.durationSeconds(), base.startLat(), base.startLon(),
                base.endLat(), base.endLon(), base.startOdometerKm(), base.endOdometerKm(), base.distanceKm(),
                base.note(), started, active, trip);
    }

    @Transactional(readOnly = true)
    public Page<ShiftDto> shifts(long tenantId, Long driverId, Instant from, Instant to, int pageNumber, int pageSize) {
        TimeRanges.Range range = TimeRanges.of(from, to, Duration.ofDays(7), MAX_SHIFT_RANGE);
        return repo.searchShifts(tenantId, driverId, range.from(), range.to(), pageNumber, pageSize).map(WorkforceService::shiftDto);
    }

    /** Working hours of one driver: totals over the range (default last 7 days) plus the open shift. */
    @Transactional(readOnly = true)
    public ShiftHistoryDto workingHours(long tenantId, long driverId, Instant from, Instant to) {
        TimeRanges.Range range = TimeRanges.of(from, to, Duration.ofDays(7), MAX_SHIFT_RANGE);
        List<ShiftDto> shifts = repo.searchShifts(tenantId, driverId, range.from(), range.to(), 1, 500)
                .map(WorkforceService::shiftDto).getContent();
        long total = shifts.stream().mapToLong(ShiftDto::durationSeconds).sum();
        long longest = shifts.stream().mapToLong(ShiftDto::durationSeconds).max().orElse(0);
        WorkSummary summary = new WorkSummary(range.from(), range.to(), shifts.size(), total,
                Math.round(total / 36.0) / 100.0, shifts.isEmpty() ? 0 : total / shifts.size(), longest);
        return new ShiftHistoryDto(summary, currentShift(tenantId, driverId), shifts);
    }

    public static ShiftDto shiftDto(ShiftRow s) {
        Instant end = s.endedAt() == null ? Times.now() : s.endedAt();
        BigDecimal distance = s.startOdometerKm() != null && s.endOdometerKm() != null
                ? s.endOdometerKm().subtract(s.startOdometerKm()) : null;
        return new ShiftDto(s.id(), s.driverId(), s.driverName(), s.deviceId(), s.deviceName(), s.startedAt(), s.endedAt(),
                s.endedAt() == null, Duration.between(s.startedAt(), end).getSeconds(), s.startLat(), s.startLon(),
                s.endLat(), s.endLon(), s.startOdometerKm(), s.endOdometerKm(), distance, s.note(), List.of(), null, null);
    }

    // ---- readiness checklist ------------------------------------------------------------------------

    /**
     * Every template item must be answered exactly once. The vehicle defaults to the dispatch's vehicle, then the
     * driver's current assignment. A failed critical item notifies the dispatch creator.
     */
    @Transactional
    public ChecklistDto submitChecklist(AuthPrincipal actor, long driverId, ChecklistRequest req) {
        long tenantId = actor.tenantId();
        activeDriver(tenantId, driverId);
        Map<String, ChecklistItem> template = CHECKLIST.stream()
                .collect(Collectors.toMap(ChecklistItem::key, i -> i, (a, b) -> a, LinkedHashMap::new));
        Set<String> seen = new HashSet<>();
        for (ItemResult r : req.items()) {
            if (!template.containsKey(r.key())) {
                throw new ApiException(ErrorCode.INVALID_VALUE, "Unknown checklist item " + r.key());
            }
            if (!seen.add(r.key())) {
                throw new ApiException(ErrorCode.INVALID_VALUE, "Checklist item " + r.key() + " is answered twice");
            }
        }
        List<String> missing = template.keySet().stream().filter(k -> !seen.contains(k)).toList();
        if (!missing.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "Missing checklist items: " + String.join(", ", missing));
        }
        DispatchRepository.Row dispatch = req.dispatchId() == null ? null : dispatches.find(tenantId, req.dispatchId())
                .filter(d -> d.driverId() == driverId).orElseThrow(() -> ApiException.notFound("Dispatch"));
        Long deviceId = req.deviceId() != null ? req.deviceId() : dispatch != null ? Long.valueOf(dispatch.deviceId())
                : drivers.currentOfDriver(tenantId, driverId, Times.now()).map(DriverRepository.AssignmentRow::deviceId).orElse(null);
        if (deviceId != null) {
            devices.findActive(tenantId, deviceId).orElseThrow(() -> ApiException.notFound("Device"));
        }
        Map<String, ItemResult> answers = req.items().stream().collect(Collectors.toMap(ItemResult::key, r -> r));
        List<ChecklistItemDto> items = new ArrayList<>();
        for (ChecklistItem t : template.values()) {
            ItemResult a = answers.get(t.key());
            items.add(new ChecklistItemDto(t.key(), t.label(), t.category(), t.critical(), a.passed(), Rows.trimToNull(a.note())));
        }
        int failed = (int) items.stream().filter(i -> !i.passed()).count();
        boolean criticalFailed = items.stream().anyMatch(i -> i.critical() && !i.passed());
        Long shiftId = repo.openShift(tenantId, driverId).map(ShiftRow::id).orElse(null);
        long id = repo.insertChecklist(tenantId, driverId, deviceId, req.dispatchId(), shiftId, json(items), failed == 0, failed,
                Rows.trimToNull(req.note()));
        if (criticalFailed && dispatch != null) {
            notifications.notify(tenantId, dispatch.createdBy(), NotificationService.TYPE_SHIFT, 2,
                    "Readiness check failed: " + dispatch.title(), dispatch.driverName() + " reported "
                            + failed + " failed item(s)", "CHECKLIST", id);
        }
        return checklistDto(repo.findChecklist(tenantId, id).orElseThrow());
    }

    @Transactional(readOnly = true)
    public Page<ChecklistDto> checklists(long tenantId, Long driverId, Instant from, Instant to, int pageNumber, int pageSize) {
        TimeRanges.Range range = TimeRanges.of(from, to, Duration.ofDays(7), MAX_SHIFT_RANGE);
        return repo.searchChecklists(tenantId, driverId, range.from(), range.to(), pageNumber, pageSize).map(this::checklistDto);
    }

    private ChecklistDto checklistDto(ChecklistRow c) {
        List<ChecklistItemDto> items;
        try {
            items = mapper.readValue(c.items(), ITEMS);
        } catch (JsonProcessingException e) {
            items = List.of();
        }
        boolean criticalFailed = items.stream().anyMatch(i -> i.critical() && !i.passed());
        return new ChecklistDto(c.id(), c.driverId(), c.driverName(), c.deviceId(), c.deviceName(), c.dispatchId(),
                c.shiftId(), c.allPassed(), c.failedCount(), criticalFailed, items, c.note(), c.submittedAt());
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private void activeDriver(long tenantId, long driverId) {
        drivers.findActive(tenantId, driverId).filter(r -> "ACTIVE".equals(r.status()))
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_REFERENCE, "Unknown or inactive driver"));
    }
}
