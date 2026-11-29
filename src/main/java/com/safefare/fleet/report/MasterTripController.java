package com.safefare.fleet.report;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.report.MasterTripReportService.ListFilter;
import com.safefare.fleet.report.MasterTripReportService.MasterTripReportDto;
import com.safefare.fleet.report.MasterTripReportService.MasterTripRow;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * Master Trip (dispatch-level) reports: one report per dispatch covering its whole journey across all its GPS trips.
 * masterTripId = dispatch id. Separate from GET /reports/trips/{tripId}, which is unchanged. Read: report.read.
 */
@RestController
@RequestMapping("/api/v1/reports/master-trips")
@PreAuthorize("hasAuthority('report.read')")
@Validated
public class MasterTripController {

    private final MasterTripReportService masterTrips;

    public MasterTripController(MasterTripReportService masterTrips) {
        this.masterTrips = masterTrips;
    }

    /**
     * Master trips (dispatches) scheduled to start in [from, to) (default last 7 days, at most 92), newest first, with
     * scheduled / driver / GPS start and completion times, methods and the number of linked GPS trips. status:
     * ASSIGNED, ACCEPTED, DECLINED, IN_PROGRESS, COMPLETED, CANCELLED; startMethod / completionMethod: MANUAL, GPS_AUTO.
     */
    @GetMapping
    public ApiResponse<List<MasterTripRow>> list(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) Long driverId,
            @RequestParam(required = false) Long deviceId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String startMethod,
            @RequestParam(required = false) String completionMethod,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(masterTrips.list(CurrentUser.tenantId(), new ListFilter(from, to, driverId, deviceId,
                status, startMethod, completionMethod, pageNumber, pageSize)));
    }

    /**
     * Complete dispatch report over the journey window (GPS departure .. GPS arrival, falling back to the driver's
     * times): master trip and journey times (scheduled, driver-recorded, GPS-detected, kept separately), totals from
     * the stored GPS points, the GPS trips and the gaps between them, and the same sections as the trip report -
     * vehicle, driver, route (downsampled to maxRoutePoints), stops, mileage, speed and overspeed above speedLimitKmh,
     * safety score, AI alerts, alarms, platform alerts (with evidence when includeEvidence), geofence events, bus stop
     * visits and passenger counts, alcohol checks, checklist, media, video files and one timeline.
     */
    @GetMapping("/{masterTripId}")
    public ApiResponse<MasterTripReportDto> detail(
            @PathVariable long masterTripId,
            @RequestParam(defaultValue = "true") boolean includeRoute,
            @RequestParam(defaultValue = "1000") @Min(2) @Max(5000) int maxRoutePoints,
            @RequestParam(defaultValue = "80") @DecimalMin("1") @DecimalMax("300") double speedLimitKmh,
            @RequestParam(defaultValue = "0.8") @DecimalMin("0") @DecimalMax("20") double idleLitresPerHour,
            @RequestParam(defaultValue = "true") boolean includeEvidence) {
        return ApiResponse.ok(masterTrips.detail(CurrentUser.tenantId(), masterTripId, new TripReportService.Options(
                maxRoutePoints, speedLimitKmh, idleLitresPerHour, includeRoute, includeEvidence)));
    }
}
