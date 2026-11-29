package com.safefare.fleet.dispatch;

import com.safefare.fleet.common.geo.Geo;

/**
 * Circular origin / destination zone with exit hysteresis: inside within {@code radiusM}, outside beyond
 * {@code radiusM + hysteresisM}; in between the vehicle is neither (GPS jitter at the edge never flaps).
 */
record GpsZone(double lat, double lon, double radiusM, double hysteresisM) {

    double distanceM(GpsPoint p) {
        return Geo.metres(lat, lon, p.lat(), p.lon());
    }

    boolean inside(GpsPoint p) {
        return distanceM(p) <= radiusM;
    }

    boolean outside(GpsPoint p) {
        return distanceM(p) > radiusM + hysteresisM;
    }
}
