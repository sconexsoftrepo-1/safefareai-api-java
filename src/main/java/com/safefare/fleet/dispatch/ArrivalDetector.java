package com.safefare.fleet.dispatch;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Detects the arrival at the destination in time-ordered GPS points taken after the journey start. The vehicle must
 * first be away from the destination (a point beyond radius + hysteresis, so a round trip or a start next to the
 * destination is not an instant arrival), then stay inside the zone for {@code dwell} without a point outside.
 * GPS loss while standing inside (engine off at the destination) also counts once the dwell time has passed by
 * {@code now}, provided the last point inside was not moving. Arrival time = first point of the dwell run.
 * Pure function: no I/O.
 */
final class ArrivalDetector {

    enum State { NONE, ARRIVING, ARRIVED }

    record Result(State state, Instant enteredAt, Instant confirmedAt) {
    }

    private ArrivalDetector() {
    }

    static Result detect(List<GpsPoint> points, GpsZone destination, Instant now, DispatchGpsProperties p) {
        return detect(points, destination, now, p.arrivalDwell(), p.movingKmh());
    }

    static Result detect(List<GpsPoint> points, GpsZone destination, Instant now, Duration dwell, double movingKmh) {
        boolean away = false;
        Instant runStart = null;
        GpsPoint lastInside = null;
        for (GpsPoint pt : points) {
            if (destination.outside(pt)) {
                away = true;
                runStart = null;
                lastInside = null;
                continue;
            }
            if (!away) {
                continue;
            }
            if (destination.inside(pt)) {
                if (runStart == null) {
                    runStart = pt.time();
                }
                lastInside = pt;
            }
            if (runStart != null && Duration.between(runStart, pt.time()).compareTo(dwell) >= 0) {
                return new Result(State.ARRIVED, runStart, runStart.plus(dwell));
            }
        }
        if (runStart == null) {
            return new Result(State.NONE, null, null);
        }
        boolean standing = lastInside != null && (lastInside.speedKmh() == null || lastInside.speedKmh() < movingKmh);
        if (standing && Duration.between(runStart, now).compareTo(dwell) >= 0) {
            return new Result(State.ARRIVED, runStart, runStart.plus(dwell));
        }
        return new Result(State.ARRIVING, runStart, null);
    }
}
