package com.safefare.fleet.journey;

import com.safefare.fleet.common.geo.Geo;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Pure calculations of the journey association: the distance of the part of a vendor trip inside a dispatch, and
 * whether the interval between two trips is a real stop or a tracking gap. No I/O.
 */
final class JourneyMath {

    /** Steps implying a faster speed are GPS jumps and add no distance (same rule as the trip builder). */
    static final double MAX_STEP_KMH = 250;

    /** A stored GPS point; accOn is the engine (ACC) flag when the device reports it. */
    record Pos(Instant time, double lat, double lon, Float speedKmh, Boolean accOn) {
    }

    /** km is null when the part could not be isolated from the GPS points. */
    record Distance(BigDecimal km, boolean isolated) {
    }

    enum StopKind { STOP, TRACKING_GAP }

    /**
     * locationSource GPS: average of the points near where the vehicle stopped; TRIP_END: the previous trip's end.
     * driftM: furthest distance from where the vehicle stopped (null without evidence).
     */
    record StopEvidence(StopKind kind, Double lat, Double lon, String locationSource, int positionCount,
                        Integer maxGapSeconds, Integer engineOffSeconds, Integer driftM) {
    }

    private JourneyMath() {
    }

    /**
     * Distance driven in [from, to) from time-ordered points inside that window. Isolated only when the points cover
     * the whole window: the first within {@code maxGap} of from, the last within {@code maxGap} of to, and no silence
     * longer than {@code maxGap} between them. Otherwise km is null: a partial trip's distance is not counted.
     */
    static Distance distance(List<Pos> points, Instant from, Instant to, Duration maxGap) {
        if (points.isEmpty() || longer(from, points.get(0).time(), maxGap)
                || longer(points.get(points.size() - 1).time(), to, maxGap)) {
            return new Distance(null, false);
        }
        double km = 0;
        for (int i = 1; i < points.size(); i++) {
            Pos a = points.get(i - 1);
            Pos b = points.get(i);
            if (longer(a.time(), b.time(), maxGap)) {
                return new Distance(null, false);
            }
            long seconds = Duration.between(a.time(), b.time()).getSeconds();
            double step = Geo.km(a.lat(), a.lon(), b.lat(), b.lon());
            if (seconds > 0 && step / seconds * 3600 <= MAX_STEP_KMH) {
                km += step;
            }
        }
        return new Distance(BigDecimal.valueOf(km).setScale(3, RoundingMode.HALF_UP), true);
    }

    /**
     * Classifies the interval [from, to) between two consecutive trips. STOP: the vehicle stayed within
     * {@code radiusM} of where the previous trip ended, including where the next trip began (engine off with the
     * tracker silent is still a stop when it restarts from the same place). TRACKING_GAP: it moved further without a
     * recorded trip, or there is no position evidence at all. Never a confirmed stop: a person confirms it.
     *
     * @param stopLat / stopLon   where the previous trip ended (null when unknown)
     * @param resumeLat / resumeLon where the next trip began (null when unknown)
     * @param points              time-ordered points inside [from, to)
     */
    static StopEvidence classify(Instant from, Instant to, Double stopLat, Double stopLon, Double resumeLat,
                                 Double resumeLon, List<Pos> points, int radiusM) {
        int maxGap = maxGapSeconds(from, to, points);
        Integer engineOff = engineOffSeconds(points, to);
        Double anchorLat = stopLat;
        Double anchorLon = stopLon;
        if (anchorLat == null && !points.isEmpty()) {
            anchorLat = points.get(0).lat();
            anchorLon = points.get(0).lon();
        }
        boolean resumeKnown = resumeLat != null && resumeLon != null;
        if (anchorLat == null || (points.isEmpty() && !resumeKnown)) {
            return new StopEvidence(StopKind.TRACKING_GAP, anchorLat, anchorLon, anchorLat == null ? null : "TRIP_END",
                    points.size(), maxGap, engineOff, null);
        }
        double drift = 0;
        double sumLat = 0;
        double sumLon = 0;
        int near = 0;
        for (Pos p : points) {
            double m = Geo.metres(anchorLat, anchorLon, p.lat(), p.lon());
            drift = Math.max(drift, m);
            if (m <= radiusM) {
                sumLat += p.lat();
                sumLon += p.lon();
                near++;
            }
        }
        if (resumeKnown) {
            drift = Math.max(drift, Geo.metres(anchorLat, anchorLon, resumeLat, resumeLon));
        }
        StopKind kind = drift <= radiusM ? StopKind.STOP : StopKind.TRACKING_GAP;
        if (near > 0) {
            return new StopEvidence(kind, sumLat / near, sumLon / near, "GPS", points.size(), maxGap, engineOff,
                    (int) Math.round(drift));
        }
        return new StopEvidence(kind, anchorLat, anchorLon, "TRIP_END", points.size(), maxGap, engineOff,
                (int) Math.round(drift));
    }

    /** Longest silence in [from, to), counting the edges; the whole interval without points. */
    static int maxGapSeconds(Instant from, Instant to, List<Pos> points) {
        if (points.isEmpty()) {
            return (int) Math.max(0, Duration.between(from, to).getSeconds());
        }
        long max = Math.max(0, Duration.between(from, points.get(0).time()).getSeconds());
        for (int i = 1; i < points.size(); i++) {
            max = Math.max(max, Duration.between(points.get(i - 1).time(), points.get(i).time()).getSeconds());
        }
        max = Math.max(max, Duration.between(points.get(points.size() - 1).time(), to).getSeconds());
        return (int) max;
    }

    /** Seconds after points that reported the engine off (null when no point reports the flag). */
    static Integer engineOffSeconds(List<Pos> points, Instant to) {
        if (points.stream().allMatch(p -> p.accOn() == null)) {
            return null;
        }
        long off = 0;
        for (int i = 0; i < points.size(); i++) {
            Pos p = points.get(i);
            if (Boolean.FALSE.equals(p.accOn())) {
                Instant next = i + 1 < points.size() ? points.get(i + 1).time() : to;
                off += Math.max(0, Duration.between(p.time(), next).getSeconds());
            }
        }
        return (int) off;
    }

    private static boolean longer(Instant a, Instant b, Duration limit) {
        return Duration.between(a, b).compareTo(limit) > 0;
    }
}
