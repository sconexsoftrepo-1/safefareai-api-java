package com.safefare.fleet.sensor;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;

/** Bus capacity and passenger-summary bodies. Times are UTC. */
public final class PassengerDtos {

    public static final String CAPACITY_VEHICLE = "VEHICLE";
    public static final String CAPACITY_DEFAULT = "DEFAULT";

    private PassengerDtos() {
    }

    /** Capacity check of one stop visit. Counts above capacity are reported as they are, never capped. */
    public record CapacityDto(int busCapacity,
                              @Schema(allowableValues = {CAPACITY_VEHICLE, CAPACITY_DEFAULT}) String capacitySource,
                              boolean actualOverCapacity, boolean sensorOverCapacity,
                              @Schema(description = "max(0, actualCount - busCapacity)") int actualOverCapacityBy,
                              @Schema(description = "max(0, sensorCount - busCapacity)") int sensorOverCapacityBy) {
    }

    /**
     * Passenger analytics of one bus over a window. Stop counts: compared = both counts known; matched = compared and
     * difference 0; mismatched = compared and difference != 0; overCapacityStops = either count above capacity;
     * missingBmsStops = no actual count; missingSensorStops = no sensor count.
     */
    public record PassengerSummaryDto(long deviceId, String deviceName, String terminalNo, Instant fromUtc, Instant toUtc,
                                      int busCapacity,
                                      @Schema(allowableValues = {CAPACITY_VEHICLE, CAPACITY_DEFAULT}) String capacitySource,
                                      @Schema(description = "Actual count at the latest visit that has one") Integer latestActualCount,
                                      Instant latestActualAt,
                                      @Schema(description = "Sensor count at the latest visit that has one") Integer latestSensorCount,
                                      Instant latestSensorAt,
                                      @Schema(description = "sensor - actual at the latest compared visit") Integer latestDifference,
                                      Instant latestComparedAt,
                                      boolean actualOverCapacity, boolean sensorOverCapacity,
                                      int actualOverCapacityBy, int sensorOverCapacityBy,
                                      int totalStops, int comparedStops, int matchedStops, int mismatchedStops,
                                      int overCapacityStops, int missingBmsStops, int missingSensorStops,
                                      @Schema(description = "matchedStops / comparedStops * 100; null when nothing compared")
                                      Double matchRatePct,
                                      Integer maximumActualPassengerCount, Integer maximumSensorPassengerCount,
                                      @Schema(description = "Latest stop visit, IR reading or BMS record time in the window")
                                      Instant lastUpdatedAt, boolean truncated) {
    }
}
