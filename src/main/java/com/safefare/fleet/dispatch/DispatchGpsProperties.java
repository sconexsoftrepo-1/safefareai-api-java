package com.safefare.fleet.dispatch;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

/**
 * GPS-based automatic start / completion of dispatches ({@code fleet.dispatch-gps.*}).
 *
 * @param enabled               run the background job (enable on one instance only)
 * @param interval              delay between two runs
 * @param defaultRadiusM        origin / destination zone radius when the dispatch has none
 * @param exitHysteresisM       the vehicle has left a zone only when this far outside the radius (GPS jitter)
 * @param movingKmh             speed at or above which a point counts as moving
 * @param originMinPresence     the vehicle must have been inside the origin zone at least this long before departing
 * @param originLookback        positions this far before the start window are read to find the origin presence
 *                              (a vehicle parked overnight at the origin)
 * @param sustainedMovement     after leaving the origin, the vehicle must keep moving at least this long ...
 * @param minDepartureDistanceM ... get at least this far (straight line) from the origin ...
 * @param minPathDistanceM      ... and drive at least this far along its path
 * @param maxPositionGap        GPS silence longer than this breaks a movement run (signal loss)
 * @param earlyStartTolerance   a departure counts from this long before the scheduled start
 * @param arrivalDwell          the vehicle must stay inside the destination zone this long to be arrived
 * @param overdueGrace          no arrival this long after the scheduled end: NOT_REACHED (no auto completion)
 * @param lateDetectionGrace    GPS times are still added this long after a manual completion
 * @param autoStartFrom         statuses GPS may move to IN_PROGRESS (ASSIGNED: the driver never accepted)
 * @param autoComplete          GPS arrival moves IN_PROGRESS to COMPLETED (false: only system_completed_at)
 * @param maxDispatchesPerRun   safety bound for one run
 */
@ConfigurationProperties(prefix = "fleet.dispatch-gps")
public record DispatchGpsProperties(boolean enabled, Duration interval, Integer defaultRadiusM, Integer exitHysteresisM,
                                    Double movingKmh, Duration originMinPresence, Duration originLookback,
                                    Duration sustainedMovement, Integer minDepartureDistanceM,
                                    Integer minPathDistanceM, Duration maxPositionGap, Duration earlyStartTolerance,
                                    Duration arrivalDwell, Duration overdueGrace, Duration lateDetectionGrace,
                                    List<String> autoStartFrom, Boolean autoComplete, Integer maxDispatchesPerRun) {

    public DispatchGpsProperties {
        interval = interval == null ? Duration.ofSeconds(60) : interval;
        defaultRadiusM = defaultRadiusM == null ? 150 : defaultRadiusM;
        exitHysteresisM = exitHysteresisM == null ? 50 : exitHysteresisM;
        movingKmh = movingKmh == null ? 5.0 : movingKmh;
        originMinPresence = originMinPresence == null ? Duration.ofMinutes(1) : originMinPresence;
        originLookback = originLookback == null ? Duration.ofHours(12) : originLookback;
        sustainedMovement = sustainedMovement == null ? Duration.ofMinutes(2) : sustainedMovement;
        minDepartureDistanceM = minDepartureDistanceM == null ? 300 : minDepartureDistanceM;
        minPathDistanceM = minPathDistanceM == null ? 500 : minPathDistanceM;
        maxPositionGap = maxPositionGap == null ? Duration.ofMinutes(3) : maxPositionGap;
        earlyStartTolerance = earlyStartTolerance == null ? Duration.ofMinutes(30) : earlyStartTolerance;
        arrivalDwell = arrivalDwell == null ? Duration.ofMinutes(5) : arrivalDwell;
        overdueGrace = overdueGrace == null ? Duration.ofHours(6) : overdueGrace;
        lateDetectionGrace = lateDetectionGrace == null ? Duration.ofHours(6) : lateDetectionGrace;
        autoStartFrom = autoStartFrom == null || autoStartFrom.isEmpty() ? List.of("ASSIGNED", "ACCEPTED") : List.copyOf(autoStartFrom);
        autoComplete = autoComplete == null || autoComplete;
        maxDispatchesPerRun = maxDispatchesPerRun == null ? 500 : maxDispatchesPerRun;
    }

    /** Defaults for tests and callers without configuration. */
    public static DispatchGpsProperties defaults() {
        return new DispatchGpsProperties(false, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null);
    }
}
