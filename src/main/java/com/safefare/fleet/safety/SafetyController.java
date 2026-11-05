package com.safefare.fleet.safety;

import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.safety.SafetyService.AnalyticsDto;
import com.safefare.fleet.safety.SafetyService.DriverScoreDto;
import com.safefare.fleet.safety.SafetyService.ScoreDto;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/** Safety analytics and scores from local alarm and trip data. Default range last 30 days, at most 366 days. */
@RestController
@RequestMapping("/api/v1")
public class SafetyController {

    private static final String DRIVER_READ = "hasAuthority('alarm.read')";

    private final SafetyService safety;
    private final SafetyInsightsService insights;

    public SafetyController(SafetyService safety, SafetyInsightsService insights) {
        this.safety = safety;
        this.insights = insights;
    }

    /**
     * Risky locations: alarm counts per grid cell (cellDegrees 0.001-1; 0.01 is about 1.1 km), densest first, at most
     * 2000 cells. Optional bounding box (south, west, north, east) and maxSeverity (1 = severe only, 2 = severe and
     * moderate).
     */
    @GetMapping("/safety/heatmap")
    @PreAuthorize("hasAuthority('alarm.read')")
    public ApiResponse<SafetyInsightsService.HeatmapDto> heatmap(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "0.01") @DecimalMin("0.001") @DecimalMax("1") double cellDegrees,
            @RequestParam(required = false) List<Integer> alarmTypeIds,
            @RequestParam(required = false) @Min(1) @Max(4) Integer maxSeverity,
            @RequestParam(required = false) Double south, @RequestParam(required = false) Double west,
            @RequestParam(required = false) Double north, @RequestParam(required = false) Double east) {
        return ApiResponse.ok(insights.heatmap(CurrentUser.tenantId(), from, to, cellDegrees, alarmTypeIds, maxSeverity,
                south, west, north, east));
    }

    /**
     * False-positive feedback: share of handled alarms closed as FALSE_POSITIVE overall, per alarm type and per
     * device (top 50). Use it to find noisy devices and tune ADAS / DMS thresholds (commands ADAS_PARAMS, DMS_PARAMS).
     */
    @GetMapping("/safety/false-positives")
    @PreAuthorize("hasAuthority('alarm.read')")
    public ApiResponse<SafetyInsightsService.FalsePositiveDto> falsePositives(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
        return ApiResponse.ok(insights.falsePositives(CurrentUser.tenantId(), from, to));
    }

    @GetMapping("/safety/analytics")
    @PreAuthorize("hasAuthority('alarm.read')")
    public ApiResponse<AnalyticsDto> analytics(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
        return ApiResponse.ok(safety.analytics(CurrentUser.tenantId(), from, to));
    }

    @GetMapping("/safety/scores/vehicles")
    @PreAuthorize("hasAuthority('alarm.read')")
    public ApiResponse<List<ScoreDto>> vehicleScores(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(safety.vehicleScores(CurrentUser.tenantId(), from, to, pageNumber, pageSize));
    }

    @GetMapping("/safety/scores/drivers")
    @PreAuthorize(DRIVER_READ)
    public ApiResponse<List<ScoreDto>> driverScores(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(safety.driverScores(CurrentUser.tenantId(), from, to, pageNumber, pageSize));
    }

    @GetMapping("/drivers/{id}/safety-score")
    @PreAuthorize(DRIVER_READ)
    public ApiResponse<DriverScoreDto> driverScore(
            @PathVariable long id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
        return ApiResponse.ok(safety.driverScore(CurrentUser.tenantId(), id, from, to));
    }

    /** Driver Safety History: alarms attributed to the driver. */
    @GetMapping("/drivers/{id}/safety-events")
    @PreAuthorize(DRIVER_READ)
    public ApiResponse<List<AlertRow>> driverEvents(
            @PathVariable long id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(safety.driverEvents(CurrentUser.tenantId(), id, from, to, pageNumber, pageSize));
    }
}
