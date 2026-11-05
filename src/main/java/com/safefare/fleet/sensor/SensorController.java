package com.safefare.fleet.sensor;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.security.CurrentUser;
import com.safefare.fleet.sensor.SensorDtos.DeviceStopsDto;
import com.safefare.fleet.sensor.SensorDtos.IngestResultDto;
import com.safefare.fleet.sensor.SensorDtos.RecalculateResultDto;
import com.safefare.fleet.sensor.SensorDtos.SensorReadingDto;
import com.safefare.fleet.sensor.SensorDtos.SensorReadingsRequest;
import com.safefare.fleet.sensor.SensorDtos.SensorTypeDto;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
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
 * Bus IoT sensors and stop-wise passenger counts. Stops are the geofences (POINT or AREA) bound to the bus or its
 * group; GPS is the stored device positions. count_of_people is an onboard snapshot per stop visit: do not sum it.
 */
@RestController
@Validated
@RequestMapping("/api/v1")
public class SensorController {

    private final SensorService sensors;

    public SensorController(SensorService sensors) {
        this.sensors = sensors;
    }

    /** The sensor catalog (1 smoke, 2 ultrasonic, 3 IR passenger count, 4 seat pressure). */
    @GetMapping("/sensors/types")
    @PreAuthorize("hasAnyAuthority('sensor.read', 'sensor.ingest')")
    public ApiResponse<List<SensorTypeDto>> types() {
        return ApiResponse.list(sensors.types());
    }

    /**
     * Stores 1-500 readings atomically (all or none). Retries of the same reading are reported as DUPLICATE; the same
     * device + sensor + timestamp with a different value answers 409. New IR readings update the stop visits.
     */
    @PostMapping("/sensors/readings")
    @PreAuthorize("hasAuthority('sensor.ingest')")
    public ApiResponse<IngestResultDto> ingest(@Valid @RequestBody SensorReadingsRequest body) {
        return ApiResponse.ok(sensors.ingest(CurrentUser.get().requireTenant(), body.readings()));
    }

    /** Raw readings of one bus, newest first. Default window: the last 24 h; at most 31 days. */
    @GetMapping("/devices/{id}/sensors/readings")
    @PreAuthorize("hasAuthority('sensor.read')")
    public ApiResponse<List<SensorReadingDto>> readings(
            @PathVariable long id,
            @RequestParam(required = false) @Min(1) Integer sensorSubId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant fromUtc,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant toUtc,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(sensors.readings(CurrentUser.tenantId(), id, sensorSubId, fromUtc, toUtc, pageNumber, pageSize));
    }

    /**
     * Stop visits of one bus in chronological order, with the latest known onboard count. Default window: the last
     * 24 h; at most 31 days; at most 1000 visits (truncated=true when there are more).
     */
    @GetMapping("/devices/{id}/stops")
    @PreAuthorize("hasAuthority('sensor.read')")
    public ApiResponse<DeviceStopsDto> stops(
            @PathVariable long id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant fromUtc,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant toUtc) {
        return ApiResponse.ok(sensors.stops(CurrentUser.tenantId(), id, fromUtc, toUtc));
    }

    /** Re-evaluates the stop visits of one bus (e.g. after GPS backfill or a stop change). At most 7 days. */
    @PostMapping("/devices/{id}/stops/recalculate")
    @PreAuthorize("hasAuthority('sensor.ingest')")
    public ApiResponse<RecalculateResultDto> recalculate(
            @PathVariable long id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant fromUtc,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant toUtc) {
        return ApiResponse.ok(sensors.recalculate(CurrentUser.tenantId(), id, fromUtc, toUtc));
    }
}
