package com.safefare.fleet.common.geo;

/** Great-circle distances on the WGS84 mean radius (same formula as TripBuilder / TripReportService). */
public final class Geo {

    private static final double EARTH_KM = 6371.0088;

    private Geo() {
    }

    public static double km(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double h = Math.pow(Math.sin(dLat / 2), 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.pow(Math.sin(dLon / 2), 2);
        return 2 * EARTH_KM * Math.asin(Math.min(1, Math.sqrt(h)));
    }

    public static double metres(double lat1, double lon1, double lat2, double lon2) {
        return km(lat1, lon1, lat2, lon2) * 1000;
    }
}
