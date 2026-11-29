package com.safefare.fleet.dispatch;

import com.safefare.fleet.common.geo.Geo;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Detects the departure from the origin in time-ordered GPS points. All of these must hold:
 * <ol>
 *   <li>the vehicle was inside the origin zone for at least {@code originMinPresence} (one visit: consecutive inside
 *       points, so a vehicle parked overnight with sparse points qualifies);</li>
 *   <li>it then left the zone (a point beyond radius + hysteresis) inside [windowStart, windowEnd];</li>
 *   <li>before coming back into the zone it kept moving (speed >= movingKmh, no GPS gap > maxPositionGap) for at least
 *       {@code sustainedMovement}, got at least {@code minDepartureDistanceM} away from the origin and drove at least
 *       {@code minPathDistanceM}.</li>
 * </ol>
 * The departure time is the first point outside the zone. Movement anywhere else (without the origin visit), short
 * manoeuvres that return, crawling and GPS drift never count. Pure function: no I/O.
 */
final class DepartureDetector {

    /** Steps implying a faster speed are GPS jumps and add no distance (same rule as TripBuilder). */
    static final double MAX_STEP_KMH = 250;

    enum State { PENDING, AT_ORIGIN, DEPARTED }

    record Result(State state, Instant departedAt, GpsPoint departurePoint, Instant originLastSeenAt) {
    }

    private DepartureDetector() {
    }

    static Result detect(List<GpsPoint> points, GpsZone origin, Instant windowStart, Instant windowEnd,
                         DispatchGpsProperties p) {
        Instant presenceStart = null;
        Instant lastInside = null;
        boolean qualified = false;
        for (int i = 0; i < points.size(); i++) {
            GpsPoint pt = points.get(i);
            if (origin.inside(pt)) {
                if (presenceStart == null) {
                    presenceStart = pt.time();
                }
                lastInside = pt.time();
                if (!Duration.between(presenceStart, lastInside).minus(p.originMinPresence()).isNegative()) {
                    qualified = true;
                }
            } else if (origin.outside(pt)) {
                if (qualified && !pt.time().isBefore(windowStart) && !pt.time().isAfter(windowEnd)
                        && sustained(points, i, origin, p)) {
                    return new Result(State.DEPARTED, pt.time(), pt, lastInside);
                }
                // Left without a confirmed departure: a new origin visit must qualify again.
                presenceStart = null;
                qualified = false;
            }
            // Between radius and radius + hysteresis: neither inside nor outside.
        }
        return new Result(qualified ? State.AT_ORIGIN : State.PENDING, null, null, lastInside);
    }

    /** Movement after leaving at index {@code from}, until the vehicle comes back into the zone. */
    private static boolean sustained(List<GpsPoint> points, int from, GpsZone origin, DispatchGpsProperties p) {
        double pathM = 0;
        Instant runStart = null;
        boolean longEnough = false;
        boolean farEnough = false;
        for (int j = from; j < points.size(); j++) {
            GpsPoint q = points.get(j);
            double stepKmh = 0;
            if (j > from) {
                if (origin.inside(q)) {
                    return false; // came back before the departure was confirmed
                }
                GpsPoint a = points.get(j - 1);
                long seconds = Duration.between(a.time(), q.time()).getSeconds();
                double stepM = Geo.metres(a.lat(), a.lon(), q.lat(), q.lon());
                if (seconds > 0) {
                    stepKmh = stepM / seconds * 3.6;
                    if (stepKmh <= MAX_STEP_KMH) {
                        pathM += stepM;
                    }
                }
                if (Duration.ofSeconds(seconds).compareTo(p.maxPositionGap()) > 0) {
                    runStart = null; // signal loss breaks the movement run
                }
            }
            boolean moving = q.speedKmh() != null ? q.speedKmh() >= p.movingKmh() : stepKmh >= p.movingKmh();
            if (moving) {
                if (runStart == null) {
                    runStart = q.time();
                }
                if (Duration.between(runStart, q.time()).compareTo(p.sustainedMovement()) >= 0) {
                    longEnough = true;
                }
            } else {
                runStart = null;
            }
            if (origin.distanceM(q) >= p.minDepartureDistanceM()) {
                farEnough = true;
            }
            if (longEnough && farEnough && pathM >= p.minPathDistanceM()) {
                return true;
            }
        }
        return false;
    }
}
