package com.safefare.fleet.mobile;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.dispatch.DispatchRepository;
import com.safefare.fleet.mobile.MobileService.AlertFilter;
import com.safefare.fleet.mobile.MobileService.HomeDto;
import com.safefare.fleet.mobile.MobileService.MobileAlert;
import com.safefare.fleet.mobile.MobileService.SeveritySummary;
import com.safefare.fleet.mobile.MobileService.TripSummary;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * Fleet owner mobile app. Alerts by severity: HIGH (severity 1, severe), MEDIUM (2, moderate), LOW (3, general),
 * NORMAL (4, notice); category ALL (every alert), AI_EVENTS (AI / video detections) or ALARMS (routine device
 * alarms). Trips (dispatches) by stage: CURRENT (in progress), UPCOMING (assigned / accepted, not yet over),
 * COMPLETED. Read: alarm.read for alerts, dispatch.read for trips. Times are ISO-8601 UTC instants.
 */
@RestController
@RequestMapping("/api/v1/mobile")
@Validated
public class MobileController {

    private static final String ALERTS = "hasAuthority('alarm.read')";
    private static final String TRIPS = "hasAuthority('dispatch.read')";

    private final MobileService mobile;

    public MobileController(MobileService mobile) {
        this.mobile = mobile;
    }

    /** Home screen in one call: alert severity summary and trip stage summary. */
    @GetMapping("/home")
    @PreAuthorize(ALERTS + " and " + TRIPS)
    public ApiResponse<HomeDto> home(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "false") boolean openOnly,
            @RequestParam(required = false) Long deviceId,
            @RequestParam(required = false) Long driverId,
            @RequestParam(defaultValue = "7") @Min(1) @Max(92) int upcomingDays,
            @RequestParam(defaultValue = "3") @Min(0) @Max(MobileService.MAX_PREVIEW) int preview) {
        return ApiResponse.ok(mobile.home(CurrentUser.tenantId(), new AlertFilter(from, to, openOnly, deviceId, driverId),
                upcomingDays, preview));
    }

    /**
     * Alert counts for each severity HIGH / MEDIUM / LOW / NORMAL, split into AI events and alarms, with open counts
     * and the latest {@code preview} alerts of each severity (filtered by category). Default last 7 days, at most 92.
     */
    @GetMapping("/alerts/severity-summary")
    @PreAuthorize(ALERTS)
    public ApiResponse<SeveritySummary> severitySummary(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "false") boolean openOnly,
            @RequestParam(required = false) Long deviceId,
            @RequestParam(required = false) Long driverId,
            @RequestParam(required = false) String category,
            @RequestParam(defaultValue = "3") @Min(0) @Max(MobileService.MAX_PREVIEW) int preview) {
        return ApiResponse.ok(mobile.severitySummary(CurrentUser.tenantId(),
                new AlertFilter(from, to, openOnly, deviceId, driverId), category, preview));
    }

    /**
     * Alerts of one severity (HIGH / MEDIUM / LOW / NORMAL; all when omitted) and category (ALL / AI_EVENTS /
     * ALARMS; default ALL), newest first. Default last 7 days, at most 92.
     */
    @GetMapping("/alerts")
    @PreAuthorize(ALERTS)
    public ApiResponse<List<MobileAlert>> alerts(
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "false") boolean openOnly,
            @RequestParam(required = false) Long deviceId,
            @RequestParam(required = false) Long driverId,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(mobile.alerts(CurrentUser.tenantId(),
                new AlertFilter(from, to, openOnly, deviceId, driverId), severity, category, pageNumber, pageSize));
    }

    /** Shortcut for GET /mobile/alerts?category=AI_EVENTS. */
    @GetMapping("/ai-events")
    @PreAuthorize(ALERTS)
    public ApiResponse<List<MobileAlert>> aiEvents(
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "false") boolean openOnly,
            @RequestParam(required = false) Long deviceId,
            @RequestParam(required = false) Long driverId,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(mobile.alerts(CurrentUser.tenantId(),
                new AlertFilter(from, to, openOnly, deviceId, driverId), severity, "AI_EVENTS", pageNumber, pageSize));
    }

    /** Shortcut for GET /mobile/alerts?category=ALARMS. */
    @GetMapping("/alarms")
    @PreAuthorize(ALERTS)
    public ApiResponse<List<MobileAlert>> alarms(
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "false") boolean openOnly,
            @RequestParam(required = false) Long deviceId,
            @RequestParam(required = false) Long driverId,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(mobile.alerts(CurrentUser.tenantId(),
                new AlertFilter(from, to, openOnly, deviceId, driverId), severity, "ALARMS", pageNumber, pageSize));
    }

    /**
     * Number of CURRENT / UPCOMING / COMPLETED trips with the first {@code preview} of each. COMPLETED counts trips
     * completed in [from, to) (default last 7 days, at most 92); UPCOMING those starting within upcomingDays.
     */
    @GetMapping("/trips/summary")
    @PreAuthorize(TRIPS)
    public ApiResponse<TripSummary> tripSummary(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "7") @Min(1) @Max(92) int upcomingDays,
            @RequestParam(required = false) Long driverId,
            @RequestParam(required = false) Long deviceId,
            @RequestParam(defaultValue = "3") @Min(0) @Max(MobileService.MAX_PREVIEW) int preview) {
        return ApiResponse.ok(mobile.tripSummary(CurrentUser.tenantId(), from, to, upcomingDays, driverId, deviceId, preview));
    }

    /**
     * Trips of one stage. CURRENT: in progress, latest start first. UPCOMING: soonest first. COMPLETED: latest
     * completion first, completed in [from, to) (default last 7 days).
     */
    @GetMapping("/trips")
    @PreAuthorize(TRIPS)
    public ApiResponse<List<DispatchRepository.Row>> trips(
            @RequestParam String stage,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "7") @Min(1) @Max(92) int upcomingDays,
            @RequestParam(required = false) Long driverId,
            @RequestParam(required = false) Long deviceId,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(mobile.trips(CurrentUser.tenantId(), stage, from, to, upcomingDays, driverId, deviceId,
                pageNumber, pageSize));
    }
}
