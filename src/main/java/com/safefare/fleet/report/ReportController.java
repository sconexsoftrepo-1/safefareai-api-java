package com.safefare.fleet.report;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.report.ReportService.ActivityDto;
import com.safefare.fleet.report.ReportService.ActivityKind;
import com.safefare.fleet.report.ReportService.MediaDto;
import com.safefare.fleet.report.ReportService.MileageDto;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Times are ISO-8601 UTC instants (at most 31 days). deviceIds are local ids (default: all, at most 100). */
@RestController
@RequestMapping("/api/v1/reports")
@PreAuthorize("hasAuthority('report.read')")
public class ReportController {

    private final ReportService reports;
    private final ReportExportService exports;
    private final IdleReportService idle;
    private final JourneyReportService journey;
    private final TripReportService tripReports;

    public ReportController(ReportService reports, ReportExportService exports, IdleReportService idle,
                            JourneyReportService journey, TripReportService tripReports) {
        this.reports = reports;
        this.exports = exports;
        this.idle = idle;
        this.journey = journey;
        this.tripReports = tripReports;
    }

    /** 5.2 parking periods. */
    @GetMapping("/parking")
    public ApiResponse<List<ActivityDto>> parking(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) List<Long> deviceIds,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.sourcedPage(reports.activity(CurrentUser.tenantId(), ActivityKind.PARKING, from, to, deviceIds,
                pageNumber, pageSize));
    }

    /** 5.5 driving periods. */
    @GetMapping("/driving")
    public ApiResponse<List<ActivityDto>> driving(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) List<Long> deviceIds,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.sourcedPage(reports.activity(CurrentUser.tenantId(), ActivityKind.DRIVING, from, to, deviceIds,
                pageNumber, pageSize));
    }

    /** 5.6 mileage per device for the period. */
    @GetMapping("/mileage")
    public ApiResponse<List<MileageDto>> mileage(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) List<Long> deviceIds) {
        return ApiResponse.sourced(reports.mileage(CurrentUser.tenantId(), from, to, deviceIds));
    }

    /** 5.3 photos (mediaType 0) and videos (mediaType 1) captured by the terminals. */
    @GetMapping("/media")
    public ApiResponse<List<MediaDto>> media(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) List<Long> deviceIds,
            @RequestParam(defaultValue = "0") int mediaType,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.sourcedPage(reports.media(CurrentUser.tenantId(), from, to, deviceIds, mediaType,
                pageNumber, pageSize));
    }

    /**
     * Journey report: vehicle and driver details, trips (origin / destination, distance, duration, odometer), mileage,
     * alerts during each trip, driver performance and safety score, dispatches, geofence events and upcoming
     * maintenance in one response. deviceId or driverId is required (both = that driver on that vehicle). Local data;
     * default last 7 days, at most 31. includeAlertItems=false leaves out the flat alert list (alerts stay on the trips).
     */
    @GetMapping("/journey")
    public ApiResponse<JourneyReportService.JourneyReportDto> journey(
            @RequestParam(required = false) Long deviceId,
            @RequestParam(required = false) Long driverId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "0.8") @DecimalMin("0") @DecimalMax("20") double idleLitresPerHour,
            @RequestParam(defaultValue = "true") boolean includeAlertItems) {
        return ApiResponse.ok(journey.report(CurrentUser.tenantId(), deviceId, driverId, from, to, idleLitresPerHour,
                includeAlertItems));
    }

    /**
     * Trip-wise report: one row per trip that started in [from, to) (default last 7 days, at most 31) with driver,
     * vehicle, origin / destination, distance, odometer, durations, speeds, AI alert / routine alarm / geofence counts
     * and safety score, plus totals of every matching trip. Filters: driverId (trip driver, or the driver assigned to
     * the vehicle at the trip start), deviceIds, vehicleId, groupId, status (COMPLETED | IN_PROGRESS), distance range,
     * hasAlerts, maxSeverity (at least one alarm this severe or worse, 1 severe .. 4 notice), alarmTypeIds, keyword
     * (vehicle, terminal, plate, driver, dispatch). sort: startTime | distanceKm | durationSeconds | alertCount |
     * maxSpeedKmh | penaltyPoints, optionally ",asc" / ",desc" (default startTime,desc).
     */
    @GetMapping("/trips")
    public ApiResponse<TripReportService.TripListDto> trips(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) Long driverId,
            @RequestParam(required = false) List<Long> deviceIds,
            @RequestParam(required = false) Long vehicleId,
            @RequestParam(required = false) Long groupId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) @DecimalMin("0") BigDecimal minDistanceKm,
            @RequestParam(required = false) @DecimalMin("0") BigDecimal maxDistanceKm,
            @RequestParam(required = false) Boolean hasAlerts,
            @RequestParam(required = false) @Min(1) @Max(4) Short maxSeverity,
            @RequestParam(required = false) List<Integer> alarmTypeIds,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "0.8") @DecimalMin("0") @DecimalMax("20") double idleLitresPerHour,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.ok(tripReports.list(CurrentUser.tenantId(), new TripReportService.TripFilter(from, to,
                driverId, deviceIds, vehicleId, groupId, status, minDistanceKm, maxDistanceKm, hasAlerts, maxSeverity,
                alarmTypeIds, keyword, sort, pageNumber, pageSize), idleLitresPerHour));
    }

    /**
     * Full report of one trip: trip details, vehicle, driver (profile, vendor data, shift), dispatch, locations (start /
     * end, stops, route downsampled to maxRoutePoints), mileage (recorded, odometer, GPS, vendor daily), speed bands and
     * overspeed episodes above speedLimitKmh, safety score, AI alerts, routine alarms and platform alerts (with photo /
     * video evidence when includeEvidence), geofence events, bus stop visits with passenger counts, alcohol checks,
     * pre-trip checklist, media, recorded video files and one chronological timeline of every event.
     */
    @GetMapping("/trips/{tripId}")
    public ApiResponse<TripReportService.TripReportDto> trip(
            @PathVariable long tripId,
            @RequestParam(defaultValue = "true") boolean includeRoute,
            @RequestParam(defaultValue = "1000") @Min(2) @Max(5000) int maxRoutePoints,
            @RequestParam(defaultValue = "80") @DecimalMin("1") @DecimalMax("300") double speedLimitKmh,
            @RequestParam(defaultValue = "0.8") @DecimalMin("0") @DecimalMax("20") double idleLitresPerHour,
            @RequestParam(defaultValue = "true") boolean includeEvidence) {
        return ApiResponse.ok(tripReports.detail(CurrentUser.tenantId(), tripId, new TripReportService.Options(
                maxRoutePoints, speedLimitKmh, idleLitresPerHour, includeRoute, includeEvidence)));
    }

    /**
     * Idle and fuel waste: idling per vehicle from recorded trips (default last 7 days, at most 92), with estimated
     * idle fuel = idle hours x idleLitresPerHour.
     */
    @GetMapping("/idle")
    public ApiResponse<IdleReportService.IdleReport> idle(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) List<Long> deviceIds,
            @RequestParam(defaultValue = "0.8") @DecimalMin("0") @DecimalMax("20") double idleLitresPerHour) {
        return ApiResponse.ok(idle.idle(CurrentUser.tenantId(), from, to, deviceIds, idleLitresPerHour));
    }

    /**
     * Downloads a report as CSV, XLSX or PDF (at most 5000 rows). PARKING, DRIVING, MILEAGE and MEDIA need from and
     * to (at most 31 days); ALARMS, TRIPS and IDLE default to the last 7 days. mediaType applies to MEDIA.
     */
    @GetMapping("/export")
    public ResponseEntity<byte[]> export(
            @RequestParam ReportExportService.ReportType type,
            @RequestParam(defaultValue = "XLSX") ReportExportService.Format format,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) List<Long> deviceIds,
            @RequestParam(required = false) Integer mediaType) {
        ReportExportService.ExportFile file = exports.export(CurrentUser.tenantId(), type, format, from, to, deviceIds, mediaType);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.fileName()).build().toString())
                .contentType(MediaType.parseMediaType(file.contentType()))
                .body(file.content());
    }
}
