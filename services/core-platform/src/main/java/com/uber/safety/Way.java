package com.uber.safety;

import com.uber.routing.GeoPoint;

import java.util.List;

/**
 * The way a car is expected to take: the line on the map from where it was to its
 * destination. Answers two questions about a position: how far from the line is it,
 * and how much of the line is still ahead?
 *
 * <p>Calculated on a flat map in metres around the first point. In a city that is
 * wrong by a few centimetres, and much cheaper than angles on a sphere.
 */
final class Way {

    /** Of parts of the line that are about equally near, the one that fits to where the car was before is meant. */
    private static final double SAME = 30;
    private static final double METERS_PER_DEGREE = 111_195;

    private final double lat0;
    private final double lng0;
    private final double metersPerLng;
    private final double[] x;
    private final double[] y;
    /** Metres along the line from its beginning up to each point. */
    private final double[] along;

    /**
     * @param off       metres from the line
     * @param remaining metres of the line that are still ahead
     */
    record Place(double off, double remaining) {
    }

    /** @param line at least one point; a way of no length for a car that is there already */
    Way(List<GeoPoint> line) {
        lat0 = line.getFirst().lat();
        lng0 = line.getFirst().lng();
        metersPerLng = METERS_PER_DEGREE * Math.cos(Math.toRadians(lat0));
        x = new double[line.size()];
        y = new double[line.size()];
        along = new double[line.size()];
        for (int i = 0; i < x.length; i++) {
            x[i] = (line.get(i).lng() - lng0) * metersPerLng;
            y[i] = (line.get(i).lat() - lat0) * METERS_PER_DEGREE;
            along[i] = i == 0 ? 0 : along[i - 1] + Math.hypot(x[i] - x[i - 1], y[i] - y[i - 1]);
        }
    }

    double length() {
        return along[along.length - 1];
    }

    /**
     * @param before metres that were ahead at the last position. A way can pass the same
     *               street twice (round a block, or a turn at the next crossing); without this,
     *               a car on the way out would sometimes be taken for one on the way back.
     */
    Place place(GeoPoint at, double before) {
        double px = (at.lng() - lng0) * metersPerLng;
        double py = (at.lat() - lat0) * METERS_PER_DEGREE;
        if (x.length == 1) {
            return new Place(Math.hypot(px, py), 0);
        }
        double nearest = Double.MAX_VALUE;
        for (int i = 1; i < x.length; i++) {
            nearest = Math.min(nearest, Math.hypot(px - footX(i, px, py), py - footY(i, px, py)));
        }
        Place best = null;
        for (int i = 1; i < x.length; i++) {
            double fx = footX(i, px, py);
            double fy = footY(i, px, py);
            double off = Math.hypot(px - fx, py - fy);
            if (off <= nearest + SAME) {
                double remaining = length() - along[i - 1] - Math.hypot(fx - x[i - 1], fy - y[i - 1]);
                if (best == null || Math.abs(remaining - before) < Math.abs(best.remaining() - before)) {
                    best = new Place(off, remaining);
                }
            }
        }
        return best;
    }

    /** The point of a piece of the line that is nearest to p; never beyond its ends. */
    private double footX(int i, double px, double py) {
        return x[i - 1] + share(i, px, py) * (x[i] - x[i - 1]);
    }

    private double footY(int i, double px, double py) {
        return y[i - 1] + share(i, px, py) * (y[i] - y[i - 1]);
    }

    private double share(int i, double px, double py) {
        double dx = x[i] - x[i - 1];
        double dy = y[i] - y[i - 1];
        double square = dx * dx + dy * dy;
        return square == 0 ? 0 : Math.clamp(((px - x[i - 1]) * dx + (py - y[i - 1]) * dy) / square, 0, 1);
    }
}
