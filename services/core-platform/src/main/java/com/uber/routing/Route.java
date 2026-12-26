package com.uber.routing;

/**
 * The way from A to B by car.
 *
 * @param durationSeconds on empty roads: the map knows speed limits, not traffic
 * @param estimated       true when the map service did not answer and this is
 *                        computed from the straight line (see StraightLine)
 */
public record Route(long distanceMeters, long durationSeconds, boolean estimated) {
}
