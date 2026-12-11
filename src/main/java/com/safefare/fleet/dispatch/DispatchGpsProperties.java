package com.safefare.fleet.dispatch;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * GPS evaluation of dispatches ({@code fleet.dispatch-gps.*}): departure and arrival detection, vendor trip
 * association and stop detection. GPS never changes a dispatch's status: only the driver starts and completes it.
 *
 * @param enabled               run the background job (enable on one instance only)
 * @param interval              delay between two runs
 * @param defaultRadiusM        origin zone radius when the dispatch has none
 * @param destinationRadiusM    destination geofence radius when the dispatch has none
 * @param exitHysteresisM       the vehicle has left a zone only when this far outside the radius (GPS jitter)
 * @param movingKmh             speed at or above which a point counts as moving
 * @param originMinPresence     the vehicle must have been inside the origin zone at least this long before departing
 * @param originLookback        positions this far before the start window are read to find the origin presence
 *                              (a vehicle parked overnight at the origin)
 * @param sustainedMovement     after leaving the origin, the vehicle must keep moving at least this long ...
 * @param minDepartureDistanceM ... get at least this far (straight line) from the origin ...
 * @param minPathDistanceM      ... and drive at least this far along its path
 * @param maxPositionGap        GPS silence longer than this breaks a movement run (signal loss), and makes a partial
 *                              trip's distance not isolatable
 * @param earlyStartTolerance   a departure counts from this long before the scheduled start
 * @param arrivalDwell          the vehicle must stay inside the destination zone this long to be arrived, when the
 *                              dispatch has no destination_dwell_s
 * @param overdueGrace          no arrival this long after the scheduled end: NOT_REACHED (the dispatcher is told)
 * @param lateDetectionGrace    GPS times are still added this long after a completion
 * @param reconcileWindow       vendor trips and stops of a completed dispatch are re-associated this long after its
 *                              completion (late vendor data)
 * @param minStop               intervals between two trips shorter than this are not stops
 * @param stopRadiusM           the vehicle stayed within this distance of where it stopped: a STOP; further: TRACKING_GAP
 * @param maxDispatchesPerRun   safety bound for one run
 */
@ConfigurationProperties(prefix = "fleet.dispatch-gps")
public record DispatchGpsProperties(boolean enabled, Duration interval, Integer defaultRadiusM, Integer destinationRadiusM,
                                    Integer exitHysteresisM, Double movingKmh, Duration originMinPresence,
                                    Duration originLookback, Duration sustainedMovement, Integer minDepartureDistanceM,
                                    Integer minPathDistanceM, Duration maxPositionGap, Duration earlyStartTolerance,
                                    Duration arrivalDwell, Duration overdueGrace, Duration lateDetectionGrace,
                                    Duration reconcileWindow, Duration minStop, Integer stopRadiusM,
                                    Integer maxDispatchesPerRun) {

    public DispatchGpsProperties {
        interval = interval == null ? Duration.ofSeconds(60) : interval;
        defaultRadiusM = defaultRadiusM == null ? 150 : defaultRadiusM;
        destinationRadiusM = destinationRadiusM == null ? 200 : destinationRadiusM;
        exitHysteresisM = exitHysteresisM == null ? 50 : exitHysteresisM;
        movingKmh = movingKmh == null ? 5.0 : movingKmh;
        originMinPresence = originMinPresence == null ? Duration.ofMinutes(1) : originMinPresence;
        originLookback = originLookback == null ? Duration.ofHours(12) : originLookback;
        sustainedMovement = sustainedMovement == null ? Duration.ofMinutes(2) : sustainedMovement;
        minDepartureDistanceM = minDepartureDistanceM == null ? 300 : minDepartureDistanceM;
        minPathDistanceM = minPathDistanceM == null ? 500 : minPathDistanceM;
        maxPositionGap = maxPositionGap == null ? Duration.ofMinutes(3) : maxPositionGap;
        earlyStartTolerance = earlyStartTolerance == null ? Duration.ofMinutes(30) : earlyStartTolerance;
        arrivalDwell = arrivalDwell == null ? Duration.ofSeconds(120) : arrivalDwell;
        overdueGrace = overdueGrace == null ? Duration.ofHours(6) : overdueGrace;
        lateDetectionGrace = lateDetectionGrace == null ? Duration.ofHours(6) : lateDetectionGrace;
        reconcileWindow = reconcileWindow == null ? Duration.ofHours(24) : reconcileWindow;
        minStop = minStop == null ? Duration.ofMinutes(2) : minStop;
        stopRadiusM = stopRadiusM == null ? 150 : stopRadiusM;
        maxDispatchesPerRun = maxDispatchesPerRun == null ? 500 : maxDispatchesPerRun;
    }

    /** Defaults for tests and callers without configuration. */
    public static DispatchGpsProperties defaults() {
        return new DispatchGpsProperties(false, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null);
    }

    /** Completed dispatches stay candidates this long (late GPS times and late vendor trips). */
    public Duration completedTail() {
        return lateDetectionGrace.compareTo(reconcileWindow) > 0 ? lateDetectionGrace : reconcileWindow;
    }
}
