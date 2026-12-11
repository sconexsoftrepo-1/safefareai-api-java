package com.safefare.fleet.driverapp;

import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.api.TimeRanges;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.persistence.Rows;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.dispatch.DispatchRepository;
import com.safefare.fleet.dispatch.DispatchRepository.SwapRow;
import com.safefare.fleet.dispatch.DispatchService;
import com.safefare.fleet.dispatch.DispatchService.ReasonRequest;
import com.safefare.fleet.dispatch.DispatchService.SwapRequest;
import com.safefare.fleet.driver.DriverRepository;
import com.safefare.fleet.driver.DriverService;
import com.safefare.fleet.driver.DriverService.AssignmentDto;
import com.safefare.fleet.driver.DriverService.DriverDto;
import com.safefare.fleet.journey.JourneyRepository.StopRow;
import com.safefare.fleet.journey.JourneyService;
import com.safefare.fleet.journey.JourneyService.JourneyDto;
import com.safefare.fleet.journey.JourneyService.StopDecisionRequest;
import com.safefare.fleet.safety.SafetyService;
import com.safefare.fleet.safety.SafetyService.DriverScoreDto;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.security.CurrentUser;
import com.safefare.fleet.workforce.WorkforceService;
import com.safefare.fleet.workforce.WorkforceService.ChecklistDto;
import com.safefare.fleet.workforce.WorkforceService.ChecklistItem;
import com.safefare.fleet.workforce.WorkforceService.ChecklistRequest;
import com.safefare.fleet.workforce.WorkforceService.LeaveDto;
import com.safefare.fleet.workforce.WorkforceService.LeaveRequest;
import com.safefare.fleet.workforce.WorkforceService.ShiftDto;
import com.safefare.fleet.workforce.WorkforceService.ShiftEndRequest;
import com.safefare.fleet.workforce.WorkforceService.ShiftHistoryDto;
import com.safefare.fleet.workforce.WorkforceService.ShiftStartRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Driver mobile app. The caller must hold own.data.read and driver.app (overall driver-app access), the driver.app.*
 * code of the operation, and be linked to a driver profile (drivers.user_id); every endpoint works only on that
 * driver's own data. Sign-in is POST /api/v1/auth/login.
 */
@RestController
@RequestMapping("/api/v1/driver")
@PreAuthorize("hasAuthority('own.data.read') and hasAuthority('driver.app')")
public class DriverAppController {

    /** A method rule replaces the class rule, so every endpoint repeats the overall access. */
    private static final String APP = "hasAuthority('own.data.read') and hasAuthority('driver.app') and ";

    public record ContactRequest(@Size(max = 30) String phone, @Email @Size(max = 320) String email,
                                 @Size(max = 500) String address, @Size(max = 150) String emergencyContactName,
                                 @Size(max = 30) String emergencyContactPhone) {
    }

    public record AssignmentOverviewDto(DriverDto driver, AssignmentDto currentVehicle, DispatchRepository.Row activeTrip,
                                        DispatchRepository.Row nextTrip, List<DispatchRepository.Row> today,
                                        ShiftDto currentShift) {
    }

    private final DriverRepository drivers;
    private final DispatchService dispatches;
    private final WorkforceService workforce;
    private final SafetyService safety;
    private final AuditService audit;
    private final DriverAlertPollService alertPoll;
    private final JourneyService journeys;

    public DriverAppController(DriverRepository drivers, DispatchService dispatches, WorkforceService workforce,
                               SafetyService safety, AuditService audit, DriverAlertPollService alertPoll,
                               JourneyService journeys) {
        this.journeys = journeys;
        this.drivers = drivers;
        this.dispatches = dispatches;
        this.workforce = workforce;
        this.safety = safety;
        this.audit = audit;
        this.alertPoll = alertPoll;
    }

    // ---- profile ------------------------------------------------------------------------------------

    /** Driver Personal Information. */
    @GetMapping("/me")
    @PreAuthorize(APP + "hasAuthority('driver.app.profile.read')")
    @Transactional(readOnly = true)
    public ApiResponse<DriverDto> me() {
        AuthPrincipal me = CurrentUser.get();
        DriverRepository.Row d = driver(me);
        return ApiResponse.ok(DriverService.dto(d, current(me, d)));
    }

    /** Updates the driver's own contact details; licence and employment fields are managed by the fleet owner. */
    @PatchMapping("/me")
    @PreAuthorize(APP + "hasAuthority('driver.app.profile.update')")
    @Transactional
    public ApiResponse<DriverDto> updateMe(@Valid @RequestBody ContactRequest body) {
        AuthPrincipal me = CurrentUser.get();
        DriverRepository.Row d = driver(me);
        drivers.updateContact(me.tenantId(), d.id(), keep(body.phone(), d.phone()), keep(body.email(), d.email()),
                keep(body.address(), d.address()), keep(body.emergencyContactName(), d.emergencyContactName()),
                keep(body.emergencyContactPhone(), d.emergencyContactPhone()));
        audit.record(me.tenantId(), me.userId(), "DRIVER_SELF_UPDATE", "DRIVER", d.id(), null, Map.of("fields", "contact"));
        DriverRepository.Row updated = driver(me);
        return ApiResponse.ok(DriverService.dto(updated, current(me, updated)));
    }

    /** Driver Assigned Vehicle and Trip Details: current vehicle, active / next trip, today's trips and open shift. */
    @GetMapping("/assignment")
    @PreAuthorize(APP + "hasAuthority('driver.app.work.read')")
    @Transactional(readOnly = true)
    public ApiResponse<AssignmentOverviewDto> assignment() {
        AuthPrincipal me = CurrentUser.get();
        DriverRepository.Row d = driver(me);
        Instant dayStart = TimeRanges.startOf(TimeRanges.todayUtc());
        List<DispatchRepository.Row> today = dispatches.forDriver(me.tenantId(), d.id(), dayStart,
                dayStart.plus(Duration.ofDays(1)), null, 1, 100).getContent();
        DispatchRepository.Row active = dispatches.forDriver(me.tenantId(), d.id(), dayStart.minus(Duration.ofDays(3)),
                dayStart.plus(Duration.ofDays(1)), List.of("IN_PROGRESS"), 1, 1).stream().findFirst().orElse(null);
        Instant now = Times.now();
        DispatchRepository.Row next = dispatches.forDriver(me.tenantId(), d.id(), now, now.plus(Duration.ofDays(30)),
                List.of("ASSIGNED", "ACCEPTED"), 1, 100).stream()
                .filter(x -> x.scheduledStart().isAfter(now)).findFirst().orElse(null);
        return ApiResponse.ok(new AssignmentOverviewDto(DriverService.dto(d, null), current(me, d), active, next, today,
                workforce.currentShift(me.tenantId(), d.id())));
    }

    // ---- trips --------------------------------------------------------------------------------------

    /**
     * Driver Trip Worksheet: own dispatches overlapping [from, to) (default today + 7 days). shiftId: only the
     * dispatches started in that shift (period default: the last 92 days).
     */
    @GetMapping("/dispatches")
    @PreAuthorize(APP + "hasAuthority('driver.app.work.read')")
    public ApiResponse<List<DispatchRepository.Row>> dispatches(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) List<String> status,
            @RequestParam(required = false) Long shiftId,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.page(dispatches.forDriver(me.tenantId(), driver(me).id(), from, to, status, shiftId,
                pageNumber, pageSize));
    }

    @GetMapping("/dispatches/{id}")
    @PreAuthorize(APP + "hasAuthority('driver.app.work.read')")
    public ApiResponse<DispatchRepository.Row> dispatch(@PathVariable long id) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.ok(dispatches.getForDriver(me.tenantId(), driver(me).id(), id));
    }

    /** Driver Trip Acceptance. */
    @PostMapping("/dispatches/{id}/accept")
    @PreAuthorize(APP + "hasAuthority('driver.app.work.respond')")
    public ApiResponse<DispatchRepository.Row> accept(@PathVariable long id) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.ok(dispatches.accept(me, driver(me).id(), id));
    }

    @PostMapping("/dispatches/{id}/decline")
    @PreAuthorize(APP + "hasAuthority('driver.app.work.respond')")
    public ApiResponse<DispatchRepository.Row> decline(@PathVariable long id, @Valid @RequestBody(required = false) ReasonRequest body) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.ok(dispatches.decline(me, driver(me).id(), id, body == null ? null : body.reason()));
    }

    /**
     * Start Trip: needs an open shift (409 otherwise) and no other trip in progress. Reporting coverage starts now; a
     * vendor trip already running on the vehicle is associated as a partial segment.
     */
    @PostMapping("/dispatches/{id}/start")
    @PreAuthorize(APP + "hasAuthority('driver.app.work.execute')")
    public ApiResponse<DispatchRepository.Row> start(@PathVariable long id) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.ok(dispatches.start(me, driver(me).id(), id));
    }

    /**
     * Complete Trip: the only way a dispatch becomes COMPLETED, also the answer to a detected arrival, and available
     * without GPS. The shift stays open.
     */
    @PostMapping("/dispatches/{id}/complete")
    @PreAuthorize(APP + "hasAuthority('driver.app.work.execute')")
    public ApiResponse<DispatchRepository.Row> complete(@PathVariable long id) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.ok(dispatches.complete(me, driver(me).id(), id));
    }

    /** Not yet: the answer to a detected arrival (arrivalStatus DETECTED); the trip stays IN_PROGRESS. */
    @PostMapping("/dispatches/{id}/arrival/not-yet")
    @PreAuthorize(APP + "hasAuthority('driver.app.work.execute')")
    public ApiResponse<DispatchRepository.Row> arrivalNotYet(@PathVariable long id) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.ok(dispatches.arrivalNotYet(me, driver(me).id(), id));
    }

    /** Journey detail of an own dispatch: shift, vendor trip segments, stops, GPS route, alerts and summary. */
    @GetMapping("/dispatches/{id}/journey")
    @PreAuthorize(APP + "hasAuthority('driver.app.work.read')")
    public ApiResponse<JourneyDto> journey(@PathVariable long id) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.ok(journeys.journeyForDriver(me.tenantId(), driver(me).id(), id));
    }

    /** The driver classifies a detected stop: CONFIRMED with category FOOD / FUEL / REST / OTHER, or REJECTED. */
    @PutMapping("/dispatches/{id}/stops/{stopId}")
    @PreAuthorize(APP + "hasAuthority('driver.app.work.execute')")
    public ApiResponse<StopRow> classifyStop(@PathVariable long id, @PathVariable long stopId,
                                             @Valid @RequestBody StopDecisionRequest body) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.ok(journeys.classifyStop(me, driver(me).id(), id, stopId, body));
    }

    /** Asks the fleet owner to give one of the driver's trips to another driver (toDriverId optional). */
    @PostMapping("/dispatches/{id}/swap-requests")
    @PreAuthorize(APP + "hasAuthority('driver.app.swap.create')")
    public ResponseEntity<ApiResponse<SwapRow>> requestSwap(@PathVariable long id, @Valid @RequestBody SwapRequest body) {
        AuthPrincipal me = CurrentUser.get();
        dispatches.getForDriver(me.tenantId(), driver(me).id(), id);
        return ResponseEntity.status(201).body(ApiResponse.created(dispatches.requestSwap(me, id, body)));
    }

    // ---- shifts -------------------------------------------------------------------------------------

    /** The open shift with its dispatches, the active dispatch and any vendor trip already running on its vehicle. */
    @GetMapping("/shifts/current")
    @PreAuthorize(APP + "hasAuthority('driver.app.shift.read')")
    public ApiResponse<ShiftDto> currentShift() {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.ok(workforce.currentShift(me.tenantId(), driver(me).id()));
    }

    /** Never refused because the vehicle is already moving; the response reports the running vendor trip. */
    @PostMapping("/shifts/start")
    @PreAuthorize(APP + "hasAuthority('driver.app.shift.start')")
    public ResponseEntity<ApiResponse<ShiftDto>> startShift(@Valid @RequestBody(required = false) ShiftStartRequest body) {
        AuthPrincipal me = CurrentUser.get();
        return ResponseEntity.status(201).body(ApiResponse.created(workforce.startShift(me, driver(me).id(),
                body == null ? new ShiftStartRequest(null, null, null, null, null) : body)));
    }

    /** 409 while a dispatch of the driver is IN_PROGRESS (complete it first). */
    @PostMapping("/shifts/end")
    @PreAuthorize(APP + "hasAuthority('driver.app.shift.end')")
    public ApiResponse<ShiftDto> endShift(@Valid @RequestBody(required = false) ShiftEndRequest body) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.ok(workforce.endShift(me, driver(me).id(),
                body == null ? new ShiftEndRequest(null, null, null, null) : body));
    }

    /** Driver Current Shift and Working Hours (default last 7 days). */
    @GetMapping("/working-hours")
    @PreAuthorize(APP + "hasAuthority('driver.app.shift.read')")
    public ApiResponse<ShiftHistoryDto> workingHours(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.ok(workforce.workingHours(me.tenantId(), driver(me).id(), from, to));
    }

    // ---- leave --------------------------------------------------------------------------------------

    @GetMapping("/leave-requests")
    @PreAuthorize(APP + "hasAuthority('driver.app.leave.read')")
    public ApiResponse<List<LeaveDto>> leave(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.page(workforce.leave(me.tenantId(), status, driver(me).id(), null, null, pageNumber, pageSize));
    }

    /** Driver Leave Request (driverId in the body is ignored). */
    @PostMapping("/leave-requests")
    @PreAuthorize(APP + "hasAuthority('driver.app.leave.create')")
    public ResponseEntity<ApiResponse<LeaveDto>> requestLeave(@Valid @RequestBody LeaveRequest body) {
        AuthPrincipal me = CurrentUser.get();
        return ResponseEntity.status(201).body(ApiResponse.created(workforce.requestLeave(me, driver(me).id(), body)));
    }

    @PostMapping("/leave-requests/{id}/cancel")
    @PreAuthorize(APP + "hasAuthority('driver.app.leave.cancel')")
    public ApiResponse<LeaveDto> cancelLeave(@PathVariable long id) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.ok(workforce.cancelLeave(me, driver(me).id(), id));
    }

    // ---- safety -------------------------------------------------------------------------------------

    /** Driver Violations and Safety History (default last 30 days). */
    @GetMapping("/safety-events")
    @PreAuthorize(APP + "hasAuthority('driver.app.safety.read')")
    public ApiResponse<List<AlertRow>> safetyEvents(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.page(safety.driverEvents(me.tenantId(), driver(me).id(), from, to, pageNumber, pageSize));
    }

    @GetMapping("/safety-score")
    @PreAuthorize(APP + "hasAuthority('driver.app.safety.read')")
    public ApiResponse<DriverScoreDto> safetyScore(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.ok(safety.driverScore(me.tenantId(), driver(me).id(), from, to));
    }

    /**
     * Notification polling: the driver's AI events and alarms grouped by severity CRITICAL / HIGH / MEDIUM / LOW.
     * An alarm belongs to the driver when it names the driver, otherwise when the driver was assigned to the vehicle
     * (device) at the alarm time. First call without afterId returns the last {@code hours} (default 24); then pass
     * the returned lastId as afterId to get only newer alerts. At most {@code limit} items per category. Details of
     * one alert: GET /api/v1/alerts/{id}.
     */
    @GetMapping("/notifications/poll")
    @PreAuthorize(APP + "hasAuthority('driver.app.safety.read')")
    public ApiResponse<DriverAlertPollService.DriverAlertPoll> pollAlerts(
            @RequestParam(required = false) @Min(0) Long afterId,
            @RequestParam(defaultValue = "24") @Min(1) @Max(168) int hours,
            @RequestParam(defaultValue = "false") boolean openOnly,
            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.ok(alertPoll.poll(me.tenantId(), driver(me), afterId, hours, openOnly, limit));
    }

    // ---- readiness checklist ------------------------------------------------------------------------

    @GetMapping("/checklist-template")
    @PreAuthorize(APP + "hasAuthority('driver.app.checklist.read')")
    public ApiResponse<List<ChecklistItem>> checklistTemplate() {
        return ApiResponse.list(WorkforceService.CHECKLIST);
    }

    /** Driver Shift Readiness Checklist: every template item answered with passed true / false. */
    @PostMapping("/checklists")
    @PreAuthorize(APP + "hasAuthority('driver.app.checklist.submit')")
    public ResponseEntity<ApiResponse<ChecklistDto>> submitChecklist(@Valid @RequestBody ChecklistRequest body) {
        AuthPrincipal me = CurrentUser.get();
        return ResponseEntity.status(201).body(ApiResponse.created(workforce.submitChecklist(me, driver(me).id(), body)));
    }

    @GetMapping("/checklists")
    @PreAuthorize(APP + "hasAuthority('driver.app.checklist.read')")
    public ApiResponse<List<ChecklistDto>> checklists(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        AuthPrincipal me = CurrentUser.get();
        return ApiResponse.page(workforce.checklists(me.tenantId(), driver(me).id(), from, to, pageNumber, pageSize));
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private DriverRepository.Row driver(AuthPrincipal me) {
        return drivers.findByUser(me.tenantId(), me.userId())
                .orElseThrow(() -> ApiException.forbidden("Your account is not linked to a driver profile"));
    }

    private AssignmentDto current(AuthPrincipal me, DriverRepository.Row d) {
        return drivers.currentOfDriver(me.tenantId(), d.id(), Times.now()).map(a -> new AssignmentDto(a.id(), a.deviceId(),
                a.deviceName(), a.terminalNo(), a.driverId(), a.driverName(), a.assignedFrom(), a.assignedTo(), a.source(),
                true)).orElse(null);
    }

    private static String keep(String value, String current) {
        return value == null ? current : Rows.trimToNull(value);
    }
}
