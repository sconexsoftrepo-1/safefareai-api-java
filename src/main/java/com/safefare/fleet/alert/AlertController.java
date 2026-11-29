package com.safefare.fleet.alert;

import com.safefare.fleet.alert.AlertRepository.ActionRow;
import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.alert.AlertRepository.EvidenceRow;
import com.safefare.fleet.alert.AlertService.AlertDetailDto;
import com.safefare.fleet.alert.AlertService.AssignRequest;
import com.safefare.fleet.alert.AlertService.CommentRequest;
import com.safefare.fleet.alert.AlertService.NoteRequest;
import com.safefare.fleet.alert.AlertService.ResolveRequest;
import com.safefare.fleet.alert.AlertService.DetectionRanking;
import com.safefare.fleet.alert.AlertService.NameCount;
import com.safefare.fleet.alert.AlertService.SearchParams;
import com.safefare.fleet.alert.AlertService.StepRequest;
import com.safefare.fleet.alert.AlertService.StepsDto;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * Alerts and Safety Events on local alarm data. Read: alarm.read; handling: alarm.handle.
 * Times are ISO-8601 UTC instants.
 */
@RestController
@RequestMapping("/api/v1")
public class AlertController {

    private static final String HANDLE = "hasAuthority('alarm.handle')";

    private final AlertService alerts;

    public AlertController(AlertService alerts) {
        this.alerts = alerts;
    }

    /**
     * Alert search and filtering. status: NEW / ACKNOWLEDGED / IN_PROGRESS / RESOLVED / DISMISSED (or openOnly=true);
     * severity 1..4; kind AI / ROUTINE; keyword matches vehicle, device ID, alarm name, driver or vendor alarm id.
     */
    @GetMapping("/alerts")
    @PreAuthorize("hasAuthority('alarm.read')")
    public ApiResponse<List<AlertRow>> search(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) List<String> status,
            @RequestParam(defaultValue = "false") boolean openOnly,
            @RequestParam(required = false) List<Short> severity,
            @RequestParam(required = false) List<Integer> alarmTypeIds,
            @RequestParam(required = false) List<Long> deviceIds,
            @RequestParam(required = false) Long driverId,
            @RequestParam(required = false) Long assigneeUserId,
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(alerts.search(CurrentUser.tenantId(), new SearchParams(from, to, status, openOnly, severity,
                alarmTypeIds, deviceIds, driverId, assigneeUserId, kind, keyword, pageNumber, pageSize)));
    }

    /**
     * Alert types ranked by number of detections: most detected on top, least at the bottom. Same filters as
     * GET /alerts (default last 7 days, at most 92). Each item: rank (equal counts share a rank), alarm type, kind,
     * detections, percent of all detections, open / resolved / dismissed / false positive / severe counts, vehicles
     * and drivers involved, average speed, first and last detection. includeZero=true also lists the active types
     * without detections (at the end); limit keeps only the top N.
     */
    @GetMapping("/alerts/ranking")
    @PreAuthorize("hasAuthority('alarm.read')")
    public ApiResponse<DetectionRanking> ranking(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) List<String> status,
            @RequestParam(defaultValue = "false") boolean openOnly,
            @RequestParam(required = false) List<Short> severity,
            @RequestParam(required = false) List<Integer> alarmTypeIds,
            @RequestParam(required = false) List<Long> deviceIds,
            @RequestParam(required = false) Long driverId,
            @RequestParam(required = false) Long assigneeUserId,
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "false") boolean includeZero,
            @RequestParam(required = false) @Min(1) @Max(500) Integer limit) {
        return ApiResponse.ok(alerts.ranking(CurrentUser.tenantId(), new SearchParams(from, to, status, openOnly,
                severity, alarmTypeIds, deviceIds, driverId, assigneeUserId, kind, keyword, 1, 1), includeZero, limit));
    }

    /**
     * Alert / alarm names with their detection count only, most detections first: [{name, count}]. Same filters as
     * GET /alerts/ranking.
     */
    @GetMapping("/alerts/ranking/names")
    @PreAuthorize("hasAuthority('alarm.read')")
    public ApiResponse<List<NameCount>> rankingNames(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) List<String> status,
            @RequestParam(defaultValue = "false") boolean openOnly,
            @RequestParam(required = false) List<Short> severity,
            @RequestParam(required = false) List<Integer> alarmTypeIds,
            @RequestParam(required = false) List<Long> deviceIds,
            @RequestParam(required = false) Long driverId,
            @RequestParam(required = false) Long assigneeUserId,
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "false") boolean includeZero,
            @RequestParam(required = false) @Min(1) @Max(500) Integer limit) {
        return ApiResponse.ok(alerts.rankingNames(CurrentUser.tenantId(), new SearchParams(from, to, status, openOnly,
                severity, alarmTypeIds, deviceIds, driverId, assigneeUserId, kind, keyword, 1, 1), includeZero, limit));
    }

    /** Alert with its handling history and evidence. */
    @GetMapping("/alerts/{id}")
    @PreAuthorize("hasAuthority('alarm.read')")
    public ApiResponse<AlertDetailDto> get(@PathVariable long id) {
        return ApiResponse.ok(alerts.get(CurrentUser.tenantId(), id));
    }

    @GetMapping("/alerts/{id}/actions")
    @PreAuthorize("hasAuthority('alarm.read')")
    public ApiResponse<List<ActionRow>> actions(@PathVariable long id) {
        return ApiResponse.list(alerts.actions(CurrentUser.tenantId(), id));
    }

    /** Safety Event Evidence: video clips and images linked to the alarm. */
    @GetMapping("/alerts/{id}/evidence")
    @PreAuthorize("hasAuthority('alarm.read')")
    public ApiResponse<List<EvidenceRow>> evidence(@PathVariable long id) {
        return ApiResponse.list(alerts.evidence(CurrentUser.tenantId(), id));
    }

    @PostMapping("/alerts/{id}/acknowledge")
    @PreAuthorize(HANDLE)
    public ApiResponse<AlertDetailDto> acknowledge(@PathVariable long id, @Valid @RequestBody(required = false) NoteRequest body) {
        return ApiResponse.ok(alerts.acknowledge(CurrentUser.get(), id, body == null ? null : body.note()));
    }

    @PostMapping("/alerts/{id}/assign")
    @PreAuthorize(HANDLE)
    public ApiResponse<AlertDetailDto> assign(@PathVariable long id, @Valid @RequestBody AssignRequest body) {
        return ApiResponse.ok(alerts.assign(CurrentUser.get(), id, body));
    }

    @PostMapping("/alerts/{id}/resolve")
    @PreAuthorize(HANDLE)
    public ApiResponse<AlertDetailDto> resolve(@PathVariable long id, @Valid @RequestBody ResolveRequest body) {
        return ApiResponse.ok(alerts.resolve(CurrentUser.get(), id, body));
    }

    @PostMapping("/alerts/{id}/dismiss")
    @PreAuthorize(HANDLE)
    public ApiResponse<AlertDetailDto> dismiss(@PathVariable long id, @Valid @RequestBody(required = false) NoteRequest body) {
        return ApiResponse.ok(alerts.dismiss(CurrentUser.get(), id, body == null ? null : body.note()));
    }

    @PostMapping("/alerts/{id}/reopen")
    @PreAuthorize(HANDLE)
    public ApiResponse<AlertDetailDto> reopen(@PathVariable long id, @Valid @RequestBody(required = false) NoteRequest body) {
        return ApiResponse.ok(alerts.reopen(CurrentUser.get(), id, body == null ? null : body.note()));
    }

    @PostMapping("/alerts/{id}/comments")
    @PreAuthorize(HANDLE)
    public ApiResponse<AlertDetailDto> comment(@PathVariable long id, @Valid @RequestBody CommentRequest body) {
        return ApiResponse.ok(alerts.comment(CurrentUser.get(), id, body.note()));
    }

    /** High-priority 5-step closure: progress with step labels, the completed actions and the next step. */
    @GetMapping("/alerts/{id}/high-priority-steps")
    @PreAuthorize("hasAuthority('alarm.read')")
    public ApiResponse<StepsDto> steps(@PathVariable long id) {
        return ApiResponse.ok(alerts.steps(CurrentUser.tenantId(), id));
    }

    /** Records the next step (1-5, in order). Step 1 acknowledges a NEW alert; step 5 resolves it with outcome. */
    @PostMapping("/alerts/{id}/high-priority-steps")
    @PreAuthorize(HANDLE)
    public ApiResponse<StepsDto> step(@PathVariable long id, @Valid @RequestBody StepRequest body) {
        return ApiResponse.ok(alerts.step(CurrentUser.get(), id, body));
    }

    /** Video Timeline and Event Markers: alarms of a device in [from, to] (default last 24 h, at most 7 days). */
    @GetMapping("/devices/{id}/event-markers")
    @PreAuthorize("hasAnyAuthority('video.playback', 'alarm.read')")
    public ApiResponse<List<AlertRow>> markers(
            @PathVariable long id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
        return ApiResponse.list(alerts.markers(CurrentUser.tenantId(), id, from, to));
    }
}
