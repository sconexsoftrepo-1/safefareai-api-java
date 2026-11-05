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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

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

    public ReportController(ReportService reports, ReportExportService exports, IdleReportService idle) {
        this.reports = reports;
        this.exports = exports;
        this.idle = idle;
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
