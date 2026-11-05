package com.safefare.fleet.sensor;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.security.CurrentUser;
import com.safefare.fleet.sensor.BmsDtos.DeviceBmsDto;
import com.safefare.fleet.sensor.BmsDtos.StopComparisonReportDto;
import com.safefare.fleet.sensor.PassengerDtos.PassengerSummaryDto;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/**
 * Actual passenger counts from BMS (dbo.BMS) and their stop-wise comparison with the sensor counts. Default window:
 * the last 24 h; at most 31 days; at most 1000 rows (truncated=true when there are more).
 */
@RestController
@RequestMapping("/api/v1/devices/{id}")
public class BmsController {

    private final BmsService bms;

    public BmsController(BmsService bms) {
        this.bms = bms;
    }

    /** Actual counts per stop from BMS: boarded, alighted and passengers on board after the stop. */
    @GetMapping("/bms")
    @PreAuthorize("hasAuthority('sensor.read')")
    public ApiResponse<DeviceBmsDto> rows(
            @PathVariable long id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant fromUtc,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant toUtc) {
        return ApiResponse.ok(bms.rows(CurrentUser.tenantId(), id, fromUtc, toUtc));
    }

    /**
     * Stop by stop: the BMS actual count and the IR sensor count, each carried forward on its own
     * (count = previous + boarded - alighted), the difference (sensor - actual), the capacity check, a status
     * (MATCH, MISMATCH, NO_BMS, NO_SENSOR_COUNT, OVER_CAPACITY, OVER_CAPACITY_MISMATCH) and accuracy figures.
     */
    @GetMapping("/stops/comparison")
    @PreAuthorize("hasAuthority('sensor.read')")
    public ApiResponse<StopComparisonReportDto> comparison(
            @PathVariable long id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant fromUtc,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant toUtc) {
        return ApiResponse.ok(bms.comparison(CurrentUser.tenantId(), id, fromUtc, toUtc));
    }

    /**
     * Passenger analytics of one bus (fleet owner dashboard): latest BMS and sensor counts, capacity state, stop
     * counts by outcome, match rate and maximum counts. Default window: the last 24 h; at most 31 days.
     */
    @GetMapping("/passenger-summary")
    @PreAuthorize("hasAuthority('sensor.read')")
    public ApiResponse<PassengerSummaryDto> passengerSummary(
            @PathVariable long id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant fromUtc,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant toUtc) {
        return ApiResponse.ok(bms.summary(CurrentUser.tenantId(), id, fromUtc, toUtc));
    }
}
