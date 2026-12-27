package com.uber.safety;

import com.uber.routing.GeoPoint;
import com.uber.routing.Routes;
import com.uber.safety.RideMonitor.Fix;
import com.uber.support.SmallCity;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Makes up the positions of a ride through {@link SmallCity}, as a phone would send them: one
 * every four seconds, each some metres wrong. Generated, not recorded: there are no real rides
 * here, and nobody's movements belong into a repository.
 */
final class Drive {

    private static final long EVERY_MS = 4_000;
    static final long START = 1_798_300_000_000L;

    final List<Fix> fixes = new ArrayList<>();
    private final Random random;
    private GeoPoint at;
    private double speed = 9;
    private double noise = 8;
    private Double impact;
    long now = START;

    Drive(Random random, GeoPoint from) {
        this.random = random;
        this.at = from;
        send(0);
    }

    Drive speed(double metersPerSecond) {
        speed = metersPerSecond;
        return this;
    }

    /** Metres by which GPS is usually wrong. */
    Drive noise(double meters) {
        noise = meters;
        return this;
    }

    /** Straight on to there, which is the next crossing or another one in the same street. */
    Drive to(GeoPoint goal) {
        while (Routes.meters(at, goal) > speed * EVERY_MS / 1000) {
            double share = speed * EVERY_MS / 1000 / Routes.meters(at, goal);
            at = new GeoPoint(at.lat() + (goal.lat() - at.lat()) * share, at.lng() + (goal.lng() - at.lng()) * share);
            now += EVERY_MS;
            send(speed);
        }
        at = goal;
        return this;
    }

    Drive to(int row, int col) {
        return to(SmallCity.crossing(row, col));
    }

    Drive stand(int seconds) {
        for (long end = now + seconds * 1000L; now + EVERY_MS <= end; ) {
            now += EVERY_MS;
            send(0);
        }
        return this;
    }

    /** No position for so long: a tunnel, no network, or a broken phone. */
    Drive silent(int seconds) {
        now += seconds * 1000L;
        return this;
    }

    /** The next position says so. */
    Drive impact(double g) {
        impact = g;
        return this;
    }

    GeoPoint place() {
        return at;
    }

    private void send(double speedNow) {
        double off = noise / 111_195;
        fixes.add(new Fix(now, new GeoPoint(at.lat() + random.nextGaussian() * off, at.lng() + random.nextGaussian() * off),
                Math.max(0, speedNow + random.nextGaussian() * 0.5), noise, impact));
        impact = null;
    }
}
