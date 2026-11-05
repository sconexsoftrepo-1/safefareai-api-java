package com.safefare.fleet.sensor;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Request and response bodies of the sensor and stop-visit APIs. All times are ISO-8601 UTC. */
public final class SensorDtos {

    /** How count_of_people is to be read: an onboard snapshot, never a number to add up across stops. */
    public static final String ONBOARD_SNAPSHOT = "ONBOARD_SNAPSHOT";

    private SensorDtos() {
    }

    public record SensorTypeDto(int sensorSubId, String sensorName, String description) {
    }

    public record SensorReadingRequest(
            @Schema(description = "Identifier of the physical sensor on the bus, e.g. IR-DOOR-1")
            @NotBlank @Size(max = 100) @Pattern(regexp = "^[A-Za-z0-9._:\\-]+$",
                    message = "letters, digits and . _ : - only") String sensorId,
            @Schema(description = "1 smoke, 2 ultrasonic, 3 IR passenger count, 4 seat pressure")
            @NotNull @Min(1) Integer sensorSubId,
            @Schema(description = "Optional. Must equal the caller's tenant (or the selected tenant for the Safe-Fare Admin)")
            Long tenantId,
            @Schema(description = "dbo.devices.id of the bus") @NotNull Long deviceId,
            @Schema(description = "Reading time with an offset, e.g. 2026-11-02T09:00:00Z or 2026-11-02T14:30:00+05:30; "
                    + "stored as UTC, milliseconds") @NotNull Instant timestamp,
            @Schema(description = "Value as sent by the sensor: 25, 0, OCCUPIED, EMPTY, SMOKE_DETECTED, JSON ... "
                    + "IR (type 3) must be a whole number of people on board, or a door-counter object "
                    + "{\"in\":boarded,\"out\":alighted,\"count\":on board after the event} (count required)")
            @NotBlank @Size(max = 500) String sensorData,
            @Schema(description = "Default true. Inactive readings are stored but never used for counting")
            Boolean activeStatus) {
    }

    public record SensorReadingsRequest(@NotEmpty @Size(max = 500) List<@Valid @NotNull SensorReadingRequest> readings) {
    }

    /** CREATED: stored now; DUPLICATE: the identical reading was already stored (retry), nothing changed. */
    public record ReadingResultDto(String sensorId, long deviceId, Instant timestamp,
                                   @Schema(allowableValues = {"CREATED", "DUPLICATE"}) String status) {
    }

    public record IngestResultDto(int received, int created, int duplicates, int stopVisitsUpdated,
                                  @Schema(description = "SENSOR notifications created (one per changed sensor per "
                                          + "recipient: ADMIN and FLEET OWNER users of the tenant)") int alertsSent,
                                  @Schema(description = "Passenger alerts recorded now (over capacity, sensor-vs-BMS "
                                          + "mismatch) for the stop visits these readings affect") int passengerAlerts,
                                  List<ReadingResultDto> results) {
    }

    public record SensorReadingDto(String sensorId, int sensorSubId, String sensorName, long tenantId, String tenantName,
                                   long deviceId, Instant timestamp, String sensorData, Integer numericValue,
                                   boolean activeStatus) {
    }

    /**
     * One stop visit with both passenger counts. actualCount (BMS) and sensorCount (IR) are each carried forward on
     * their own: count = previous count of the same source + boarded - alighted, starting from 0 at the trip's first
     * stop (BMS stop_sequence 1). null = unknown (never assumed 0). Counts above busCapacity are kept and flagged.
     */
    public record StopVisitDto(long stopId, long deviceId, String stopName, BigDecimal lat, BigDecimal lon,
                               @Schema(description = "Onboard value the IR sensor itself reported at this visit (last "
                                       + "valid IR reading while the bus was at the stop). null = no valid IR reading; "
                                       + "never summed. Informational: see sensorCount")
                               Integer countOfPeople,
                               Instant stopVisitTime,
                               @Schema(description = "stop_id of the trip's first stop; null when the trip start is unknown")
                               Long tripStartStopId,
                               Integer bmsStopSequence, Integer bmsBoarded, Integer bmsAlighted,
                               @Schema(description = "BMS: previous actualCount + bmsBoarded - bmsAlighted") Integer actualCount,
                               Integer sensorBoarded, Integer sensorAlighted,
                               @Schema(description = "IR: previous sensorCount + sensorBoarded - sensorAlighted") Integer sensorCount,
                               @Schema(description = "sensorCount - actualCount") Integer difference,
                               int busCapacity, boolean actualOverCapacity, boolean sensorOverCapacity,
                               int actualOverCapacityBy, int sensorOverCapacityBy,
                               @Schema(allowableValues = {"MATCH", "MISMATCH", "NO_BMS", "NO_SENSOR_COUNT",
                                       "OVER_CAPACITY", "OVER_CAPACITY_MISMATCH"}) String comparisonStatus,
                               List<String> notes) {
    }

    public record LatestOnboardDto(int count, Instant readingTime, String sensorId) {
    }

    public record DeviceStopsDto(long deviceId, String deviceName, String terminalNo, Instant fromUtc, Instant toUtc,
                                 @Schema(allowableValues = {ONBOARD_SNAPSHOT}) String countSemantics,
                                 @Schema(description = "Latest valid IR reading of the bus at any time; null if none")
                                 LatestOnboardDto latestOnboard,
                                 int busCapacity,
                                 @Schema(allowableValues = {"VEHICLE", "DEFAULT"}) String capacitySource,
                                 int visitCount, boolean truncated, List<StopVisitDto> stops) {
    }

    /**
     * stopVisitsUpdated: dbo.stops rows inserted or changed from GPS and IR readings; passengerAlerts: alerts recorded
     * now. Passenger counts are derived on read, so they always reflect the stored data after this call.
     */
    public record RecalculateResultDto(long deviceId, Instant fromUtc, Instant toUtc, int stopVisitsUpdated,
                                       int passengerAlerts) {
    }
}
