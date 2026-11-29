package com.safefare.fleet.dispatch;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Builds synthetic GPS tracks (one point every 15 s) for the detector tests. Movement is due east. */
final class GpsTrack {

    static final int STEP_S = 15;
    /** Kilometres per degree of longitude at latitude 17.4. */
    static final double KM_PER_LON_DEG = 111.32 * Math.cos(Math.toRadians(17.4));

    private final List<GpsPoint> points = new ArrayList<>();
    private Instant time;
    private double lat;
    private double lon;

    GpsTrack(Instant start, double lat, double lon) {
        this.time = start;
        this.lat = lat;
        this.lon = lon;
    }

    /** Stands still (speed 0) for {@code seconds}. */
    GpsTrack stand(int seconds) {
        return drive(0, seconds);
    }

    /** Drives east at {@code kmh} for {@code seconds}, reporting speed {@code kmh}. */
    GpsTrack drive(double kmh, int seconds) {
        for (int s = 0; s < seconds; s += STEP_S) {
            points.add(new GpsPoint(time, lat, lon, (float) kmh));
            time = time.plusSeconds(STEP_S);
            lon += kmh / 3600 * STEP_S / KM_PER_LON_DEG;
        }
        return this;
    }

    /** No points for {@code seconds} while the vehicle keeps driving east at {@code kmh} (signal loss). */
    GpsTrack silent(double kmh, int seconds) {
        time = time.plusSeconds(seconds);
        lon += kmh / 3600 * seconds / KM_PER_LON_DEG;
        return this;
    }

    /** Jumps to a position (e.g. back to the origin). */
    GpsTrack at(double lat, double lon) {
        this.lat = lat;
        this.lon = lon;
        return this;
    }

    Instant time() {
        return time;
    }

    List<GpsPoint> points() {
        return List.copyOf(points);
    }

    static double lonOffsetKm(double km) {
        return km / KM_PER_LON_DEG;
    }
}
