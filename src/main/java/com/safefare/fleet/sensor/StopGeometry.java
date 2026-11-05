package com.safefare.fleet.sensor;

import java.util.List;

/**
 * Distances and point-in-polygon on a local equirectangular projection (metres). Accurate to well under a metre at
 * bus-stop scale (a few hundred metres), which is all stop matching needs.
 */
final class StopGeometry {

    static final double EARTH_RADIUS_M = 6_371_008.8;

    private StopGeometry() {
    }

    /** A geographic point. */
    record LatLon(double lat, double lon) {
    }

    /** Great-circle distance in metres (haversine). */
    static double distanceM(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * EARTH_RADIUS_M * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    /** True when (lat, lon) is inside the polygon (ray casting; the polygon is closed implicitly). */
    static boolean inside(List<LatLon> polygon, double lat, double lon) {
        double[][] p = project(polygon, lat, lon);
        boolean in = false;
        for (int i = 0, j = p.length - 1; i < p.length; j = i++) {
            double xi = p[i][0], yi = p[i][1], xj = p[j][0], yj = p[j][1];
            if ((yi > 0) != (yj > 0) && 0 < (xj - xi) * (0 - yi) / (yj - yi) + xi) {
                in = !in;
            }
        }
        return in;
    }

    /** Shortest distance in metres from (lat, lon) to the polygon's boundary. */
    static double distanceToBoundaryM(List<LatLon> polygon, double lat, double lon) {
        double[][] p = project(polygon, lat, lon);
        double best = Double.MAX_VALUE;
        for (int i = 0, j = p.length - 1; i < p.length; j = i++) {
            best = Math.min(best, segmentDistance(p[j][0], p[j][1], p[i][0], p[i][1]));
        }
        return best;
    }

    /** Vertex average: the reported location of an AREA stop. */
    static LatLon centroid(List<LatLon> points) {
        double lat = 0;
        double lon = 0;
        for (LatLon p : points) {
            lat += p.lat();
            lon += p.lon();
        }
        return new LatLon(lat / points.size(), lon / points.size());
    }

    /** Largest distance between any two vertices (polygon diameter). */
    static double diameterM(List<LatLon> points) {
        double max = 0;
        for (int i = 0; i < points.size(); i++) {
            for (int j = i + 1; j < points.size(); j++) {
                max = Math.max(max, distanceM(points.get(i).lat(), points.get(i).lon(), points.get(j).lat(), points.get(j).lon()));
            }
        }
        return max;
    }

    /** Vertices in metres relative to (lat0, lon0), which becomes the origin. */
    private static double[][] project(List<LatLon> polygon, double lat0, double lon0) {
        double cos = Math.cos(Math.toRadians(lat0));
        double[][] out = new double[polygon.size()][2];
        for (int i = 0; i < polygon.size(); i++) {
            out[i][0] = Math.toRadians(polygon.get(i).lon() - lon0) * cos * EARTH_RADIUS_M;
            out[i][1] = Math.toRadians(polygon.get(i).lat() - lat0) * EARTH_RADIUS_M;
        }
        return out;
    }

    /** Distance from the origin to segment (x1, y1)-(x2, y2). */
    private static double segmentDistance(double x1, double y1, double x2, double y2) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double len2 = dx * dx + dy * dy;
        double t = len2 == 0 ? 0 : Math.max(0, Math.min(1, -(x1 * dx + y1 * dy) / len2));
        double x = x1 + t * dx;
        double y = y1 + t * dy;
        return Math.sqrt(x * x + y * y);
    }
}
