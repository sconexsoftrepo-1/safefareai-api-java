package com.safefare.fleet.sensor;

import com.safefare.fleet.sensor.StopGeometry.LatLon;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Turns a device's GPS positions (oldest first) into stop visits. Pure logic: no database, no clock.
 *
 * <ul>
 *   <li><b>Entry</b>: inside the stop (POINT: within the radius; AREA: inside the polygon). When entry zones
 *       overlap, the stop whose centre is nearest wins.</li>
 *   <li><b>Hysteresis</b>: the bus has left only when a position is more than {@code exitMargin} outside the entry
 *       zone, so GPS jitter at the edge does not split one visit into several.</li>
 *   <li><b>Dwell</b>: a visit counts when the bus stayed inside at least {@code minDwell} or reported a speed at or
 *       below {@code stopSpeedKmh} inside the stop; driving straight past is not a visit.</li>
 *   <li><b>GPS gaps</b>: silence longer than {@code maxPositionGap} ends a visit with no observed departure. Nothing is
 *       interpolated.</li>
 * </ul>
 */
final class StopVisitDetector {

    /** A configured stop (an existing geofence bound to the bus or its group). */
    record Stop(long geofenceId, String name, boolean area, LatLon center, List<LatLon> polygon, double radiusM) {

        /** lat / lon as stored in dbo.stops (decimal(9,6)), so equal stops compare equal. */
        BigDecimal lat6() {
            return BigDecimal.valueOf(center.lat()).setScale(6, RoundingMode.HALF_UP);
        }

        BigDecimal lon6() {
            return BigDecimal.valueOf(center.lon()).setScale(6, RoundingMode.HALF_UP);
        }

        boolean inEntryZone(double lat, double lon) {
            return area ? StopGeometry.inside(polygon, lat, lon)
                    : StopGeometry.distanceM(center.lat(), center.lon(), lat, lon) <= radiusM;
        }

        boolean inExitZone(double lat, double lon, double exitMarginM) {
            if (area) {
                return StopGeometry.inside(polygon, lat, lon)
                        || StopGeometry.distanceToBoundaryM(polygon, lat, lon) <= exitMarginM;
            }
            return StopGeometry.distanceM(center.lat(), center.lon(), lat, lon) <= radiusM + exitMarginM;
        }

        double distanceToCenterM(double lat, double lon) {
            return StopGeometry.distanceM(center.lat(), center.lon(), lat, lon);
        }
    }

    /** One stored GPS position. */
    record Position(Instant time, double lat, double lon, Float speedKmh) {
    }

    /**
     * A confirmed visit.
     *
     * @param arrival       first position inside the stop
     * @param lastInside    last position inside the entry zone
     * @param departure     first position beyond the exit zone; null when not observed (still there, or GPS stopped)
     * @param entryBoundary the position just before arrival when it was observed outside the stop (the visit cannot
     *                      have started earlier); null when the visit was already in progress at the first position
     */
    record Visit(Stop stop, Instant arrival, Instant lastInside, Instant departure, Instant entryBoundary) {
    }

    private final double exitMarginM;
    private final Duration minDwell;
    private final double stopSpeedKmh;
    private final Duration maxPositionGap;

    StopVisitDetector(double exitMarginM, Duration minDwell, double stopSpeedKmh, Duration maxPositionGap) {
        this.exitMarginM = exitMarginM;
        this.minDwell = minDwell;
        this.stopSpeedKmh = stopSpeedKmh;
        this.maxPositionGap = maxPositionGap;
    }

    static StopVisitDetector of(PassengerCountProperties p) {
        return new StopVisitDetector(p.exitMarginM(), p.minDwell(), p.stopSpeedKmh(), p.maxPositionGap());
    }

    List<Visit> detect(List<Position> positions, List<Stop> stops) {
        List<Visit> visits = new ArrayList<>();
        if (stops.isEmpty()) {
            return visits;
        }
        Open open = null;
        Position previous = null;
        for (Position p : positions) {
            boolean continuous = previous != null && !gap(previous.time(), p.time());
            if (open != null) {
                if (!continuous) {
                    close(open, null, visits); // GPS went silent: no observed departure
                    open = null;
                } else if (open.stop.inExitZone(p.lat(), p.lon(), exitMarginM)) {
                    if (open.stop.inEntryZone(p.lat(), p.lon())) {
                        open.lastInside = p.time();
                        open.slow |= slow(p);
                    }
                    previous = p;
                    continue;
                } else {
                    close(open, p.time(), visits);
                    open = null;
                }
            }
            Stop entered = nearestEntered(stops, p);
            if (entered != null) {
                open = new Open(entered, p.time(), continuous ? previous.time() : null, slow(p));
            }
            previous = p;
        }
        if (open != null) {
            close(open, null, visits);
        }
        return visits;
    }

    private void close(Open o, Instant departure, List<Visit> out) {
        boolean dwelt = !Duration.between(o.arrival, o.lastInside).minus(minDwell).isNegative();
        if (dwelt || o.slow) {
            out.add(new Visit(o.stop, o.arrival, o.lastInside, departure, o.entryBoundary));
        }
    }

    private boolean gap(Instant a, Instant b) {
        return Duration.between(a, b).compareTo(maxPositionGap) > 0;
    }

    private boolean slow(Position p) {
        return p.speedKmh() != null && p.speedKmh() <= stopSpeedKmh;
    }

    private static Stop nearestEntered(List<Stop> stops, Position p) {
        Stop best = null;
        double bestDistance = Double.MAX_VALUE;
        for (Stop s : stops) {
            if (s.inEntryZone(p.lat(), p.lon())) {
                double d = s.distanceToCenterM(p.lat(), p.lon());
                if (d < bestDistance) {
                    best = s;
                    bestDistance = d;
                }
            }
        }
        return best;
    }

    private static final class Open {
        final Stop stop;
        final Instant arrival;
        final Instant entryBoundary;
        Instant lastInside;
        boolean slow;

        Open(Stop stop, Instant arrival, Instant entryBoundary, boolean slow) {
            this.stop = stop;
            this.arrival = arrival;
            this.entryBoundary = entryBoundary;
            this.lastInside = arrival;
            this.slow = slow;
        }
    }
}
