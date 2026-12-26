package com.uber.routing;

/**
 * The fallback when the map service does not answer: a route guessed from the
 * straight line between two points.
 *
 * <p>The numbers are fitted to 7,400 random trips in Bengaluru, asked from OSRM
 * (Day 17), so that a price does not jump when the map service fails:
 * <pre>
 *   road = the smaller of 1.8 x line and 1.3 x line + 900 m
 *   time = 90 s + road at 55 km/h
 * </pre>
 * Short trips have relatively long detours (one-way streets, the next U-turn),
 * long ones hardly any. For half of the trips over 3 km the distance is within
 * 8%; a single factor (1.3) is 25% too low for short trips.
 */
final class StraightLine {

    private static final double EARTH_RADIUS_METERS = 6_371_008.8;

    private StraightLine() {
    }

    static Route estimate(GeoPoint from, GeoPoint to) {
        double line = meters(from, to);
        double road = Math.min(1.8 * line, 1.3 * line + 900);
        double seconds = road == 0 ? 0 : 90 + road / (55 / 3.6);
        return new Route(Math.round(road), Math.round(seconds), true);
    }

    /** Haversine formula: the shortest way over the earth's surface. */
    static double meters(GeoPoint a, GeoPoint b) {
        double lat = Math.sin(Math.toRadians(b.lat() - a.lat()) / 2);
        double lng = Math.sin(Math.toRadians(b.lng() - a.lng()) / 2);
        double h = lat * lat + Math.cos(Math.toRadians(a.lat())) * Math.cos(Math.toRadians(b.lat())) * lng * lng;
        return 2 * EARTH_RADIUS_METERS * Math.asin(Math.min(1, Math.sqrt(h)));
    }
}
