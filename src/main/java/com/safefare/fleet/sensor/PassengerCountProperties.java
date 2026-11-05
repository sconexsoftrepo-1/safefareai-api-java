package com.safefare.fleet.sensor;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Stop-arrival detection and passenger counting ({@code fleet.passenger-count.*}).
 *
 * @param enabled                run the background stop-visit processor (enable on one instance only)
 * @param interval               delay between two background runs
 * @param lookback               each run (and each ingested IR reading) re-evaluates this much GPS history; re-evaluation
 *                               is idempotent, so overlapping windows are safe
 * @param stopRadiusM            entry radius around a POINT stop
 * @param exitMarginM            hysteresis: the bus has left a stop only when it is this far outside the entry zone
 * @param minDwell               a visit counts when the bus stayed inside the stop at least this long ...
 * @param stopSpeedKmh           ... or reported a speed at or below this inside the stop (otherwise it only drove past)
 * @param maxPositionGap         GPS silence longer than this ends a visit without an observed exit (no invented positions)
 * @param maxStopSizeM           AREA geofences larger than this (diameter) are not treated as stops (e.g. city boundaries)
 * @param maxPassengers          sanity bound for one IR value (in / out / count); larger values are rejected as invalid.
 *                               This is NOT the bus capacity: capacity never rejects or truncates anything
 * @param maxClockSkew           readings stamped further than this in the future are rejected
 * @param defaultBusCapacity     capacity used when the bus's vehicle has no passenger_capacity (default 44)
 * @param tripGap                two consecutive stop visits further apart than this belong to different trips
 * @param tripLookback           stop visits this far before a requested window are read to find the trip start, so the
 *                               cumulative counts of a window that begins mid-trip are correct
 * @param mismatchAlertThreshold a sensor-vs-BMS difference raises a mismatch alert from this many passengers
 */
@ConfigurationProperties(prefix = "fleet.passenger-count")
public record PassengerCountProperties(boolean enabled, Duration interval, Duration lookback, double stopRadiusM,
                                       double exitMarginM, Duration minDwell, double stopSpeedKmh,
                                       Duration maxPositionGap, double maxStopSizeM, int maxPassengers,
                                       Duration maxClockSkew, Integer defaultBusCapacity, Duration tripGap,
                                       Duration tripLookback, Integer mismatchAlertThreshold) {

    public static final int DEFAULT_BUS_CAPACITY = 44;

    public PassengerCountProperties {
        defaultBusCapacity = defaultBusCapacity == null || defaultBusCapacity < 1 ? DEFAULT_BUS_CAPACITY : defaultBusCapacity;
        tripGap = tripGap == null ? Duration.ofHours(2) : tripGap;
        tripLookback = tripLookback == null ? Duration.ofHours(12) : tripLookback;
        mismatchAlertThreshold = mismatchAlertThreshold == null || mismatchAlertThreshold < 1 ? 1 : mismatchAlertThreshold;
    }
}
