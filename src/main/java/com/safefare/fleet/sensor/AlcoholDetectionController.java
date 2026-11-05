package com.safefare.fleet.sensor;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.security.CurrentUser;
import com.safefare.fleet.sensor.AlcoholDtos.AlcoholDetectionDto;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/** Alcohol detection from the bus Alcohol Sensor (sensor type 5). Readings are sent with POST /sensors/readings. */
@RestController
@RequestMapping("/api/v1/devices/{deviceId}/sensors")
public class AlcoholDetectionController {

    private final AlcoholDetectionService alcohol;

    public AlcoholDetectionController(AlcoholDetectionService alcohol) {
        this.alcohol = alcohol;
    }

    @Operation(summary = "Alcohol detection of a bus",
            description = """
                    The latest active Alcohol Sensor reading (sensor_sub_id 5) of the bus, interpreted by exact match \
                    on the trimmed sensorData: "1" = DETECTED (alcoholDetected true), "0" = NOT_DETECTED (false), \
                    any other or empty value = INVALID_READING (null). No active reading = NO_READING (null), returned \
                    with 200. Without fromUtc/toUtc: the latest reading ever; with them: the latest reading with \
                    fromUtc <= timestamp < toUtc (either bound may be given alone). Requires sensor.read; a device \
                    of another tenant answers 404.""")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Detection result"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                    description = "INVALID_VALUE: fromUtc not before toUtc, or a malformed parameter"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "Missing or invalid JWT"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "No sensor.read"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                    description = "Device not found in the caller's tenant")})
    @GetMapping("/alcohol")
    @PreAuthorize("hasAuthority('sensor.read')")
    public ApiResponse<AlcoholDetectionDto> alcohol(
            @Parameter(description = "dbo.devices.id of the bus") @PathVariable long deviceId,
            @Parameter(description = "Inclusive lower bound, ISO-8601, e.g. 2026-11-03T00:00:00Z")
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant fromUtc,
            @Parameter(description = "Exclusive upper bound, ISO-8601, e.g. 2026-11-04T00:00:00Z")
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant toUtc) {
        return ApiResponse.ok(alcohol.latest(CurrentUser.tenantId(), deviceId, fromUtc, toUtc));
    }
}
