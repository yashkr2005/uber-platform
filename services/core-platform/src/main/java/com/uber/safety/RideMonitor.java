package com.uber.safety;

import com.uber.routing.GeoPoint;
import com.uber.routing.Routes;
import com.uber.safety.SafetyProperties.Checks;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Watches one ride by the positions of its car and says when something is not as it
 * should be. It knows no clock, no database and no Kafka: the time is that of the
 * positions, so a recorded ride gives the same answer as a live one.
 *
 * <p>A position is only about right, and now and then one is wrong by a whole street. So where
 * the car stands is the average of several, and it has moved when several in a row say so.
 *
 * <p>An alarm nobody believes is worse than none, so nothing counts at first sight:
 * <ul>
 *   <li><b>A long stop</b> is one of five minutes within some 60 metres. A red light and a
 *       traffic jam that moves now and then are none, and neither is waiting at the
 *       destination.</li>
 *   <li><b>Leaving the way</b> is not being on another street than the map had said: drivers
 *       know better ways. The car has to be away from the line for a minute, and then the
 *       map is asked for the way from where it is now. If that is no longer than what was left,
 *       it becomes the new line. Only a car that has a much longer way than before, and a minute
 *       later an even longer one, has left its way; or one that is still not nearer ten minutes later.</li>
 *   <li><b>A crash</b> is a hard impact while driving, and then no movement for 45 seconds, or
 *       no sign of life at all. A phone that falls down, or a pothole, is followed by a car
 *       that drives on. (A pothole just before a red light looks the same: that rider is asked.)</li>
 * </ul>
 */
final class RideMonitor {

    /** Where the car is, as the phone has said it. speed, accuracy and impact are null if it did not. */
    record Fix(long atMs, GeoPoint at, Double speedMps, Double accuracyM, Double impactG) {
    }

    /** @param meters how much longer the way has become, for ROUTE_LEFT; else 0 */
    record Finding(CaseKind kind, GeoPoint at, long sinceMs, int meters) {
    }

    /** So many positions in a row have to be somewhere else. */
    private static final int MOVED = 3;
    /** The place where the car stands is the average of so many positions, about a minute. */
    private static final int AVERAGE_OF = 15;
    /** An impact so long after the car was last driving is a phone that fell down. */
    private static final long IMPACT_AFTER_DRIVING_MS = 15_000;
    private static final long STOPPED_BY_IMPACT_MS = 12_000;
    /** Less than this is not "further away": the map begins at the nearest road, now here, now there. */
    private static final double FURTHER = 100;

    private final GeoPoint drop;
    private final Checks checks;
    /** The way from a point to the destination; empty if the map does not answer. */
    private final Function<GeoPoint, CompletableFuture<Optional<Way>>> map;

    private Fix last;

    private GeoPoint stoodAt;
    private int stoodFixes;
    private long stoodSince;
    private int elsewhere;
    private long elsewhereSince;
    private boolean stopFound;

    private Way way;
    private CompletableFuture<Optional<Way>> asked;
    private long askAgainAt;
    /** Metres that were ahead at the last position on the line, and the fewest there have ever been. */
    private double ahead;
    private double fewest;
    private long offSince;
    /** The shortest way back there has been since the car is somewhere else; 0: not asked yet. */
    private double worse;
    private long worseSince;

    private long droveAt;
    private Fix impact;

    RideMonitor(GeoPoint drop, Checks checks, Function<GeoPoint, CompletableFuture<Optional<Way>>> map) {
        this.drop = drop;
        this.checks = checks;
        this.map = map;
    }

    /** The next position. One that is not newer than the last is ignored: Kafka may bring it twice. */
    List<Finding> next(Fix fix) {
        if (last != null && fix.atMs() <= last.atMs()) {
            return List.of();
        }
        List<Finding> found = new ArrayList<>(1);
        speed(fix);
        stop(fix, found);
        crash(fix, found);
        way(fix, found);
        last = fix;
        return found;
    }

    /** A hard impact, and nothing for a minute. {@link #silence} says the same, once. */
    boolean silent(long nowMs) {
        return impact != null && nowMs - last.atMs() >= checks.silentAfterImpact().toMillis();
    }

    /** Called now and then, for what shows only in that nothing comes any more. */
    Optional<Finding> silence(long nowMs) {
        if (!silent(nowMs)) {
            return Optional.empty();
        }
        Finding crash = new Finding(CaseKind.POSSIBLE_CRASH, impact.at(), impact.atMs(), 0);
        impact = null;
        return Optional.of(crash);
    }

    long lastAtMs() {
        return last == null ? 0 : last.atMs();
    }

    // --- Crash ---------------------------------------------------------------------------------

    private void speed(Fix fix) {
        double speed = fix.speedMps() != null ? fix.speedMps()
                : last == null ? 0 : Routes.meters(last.at(), fix.at()) * 1000 / (fix.atMs() - last.atMs());
        if (speed >= checks.drivingMps()) {
            droveAt = fix.atMs();
        }
    }

    private void crash(Fix fix, List<Finding> found) {
        if (fix.impactG() != null && fix.impactG() >= checks.impactG() && fix.atMs() - droveAt <= IMPACT_AFTER_DRIVING_MS) {
            impact = fix;
        } else if (impact != null && fix.atMs() - impact.atMs() >= checks.stillAfterImpact().toMillis()) {
            // It stands where it was hit, or since then; the place of the impact can be a wrong one. Else it drove on.
            if (Routes.meters(impact.at(), stoodAt) <= near(impact) || stoodSince <= impact.atMs() + STOPPED_BY_IMPACT_MS) {
                found.add(new Finding(CaseKind.POSSIBLE_CRASH, impact.at(), impact.atMs(), 0));
            }
            impact = null;
        }
    }

    // --- Long stop -------------------------------------------------------------------------------

    private void stop(Fix fix, List<Finding> found) {
        if (stoodAt == null) {
            standsAt(fix, fix.atMs());
        } else if (Routes.meters(stoodAt, fix.at()) > near(fix)) {
            if (elsewhere++ == 0) {
                elsewhereSince = fix.atMs();
            }
            if (elsewhere >= MOVED) {
                standsAt(fix, elsewhereSince);
            }
        } else {
            elsewhere = 0;
            if (stoodFixes < AVERAGE_OF) {
                stoodFixes++;
                stoodAt = new GeoPoint(stoodAt.lat() + (fix.at().lat() - stoodAt.lat()) / stoodFixes,
                        stoodAt.lng() + (fix.at().lng() - stoodAt.lng()) / stoodFixes);
            }
            if (!stopFound && fix.atMs() - stoodSince >= checks.longStop().toMillis()
                    && Routes.meters(stoodAt, drop) > checks.arrivedMeters()) {
                stopFound = true;
                found.add(new Finding(CaseKind.LONG_STOP, stoodAt, stoodSince, 0));
            }
        }
    }

    private void standsAt(Fix fix, long since) {
        stoodAt = fix.at();
        stoodFixes = 1;
        stoodSince = since;
        stopFound = false;
        elsewhere = 0;
    }

    /** Within so many metres it can still be the same place. */
    private double near(Fix fix) {
        return checks.stopMeters() + (fix.accuracyM() == null ? 0 : Math.min(fix.accuracyM(), 40));
    }

    // --- Leaving the way ---------------------------------------------------------------------------

    private void way(Fix fix, List<Finding> found) {
        if (fix.accuracyM() != null && fix.accuracyM() > 100) {
            return;   // between high houses: it could be anywhere
        }
        if (asked != null) {
            if (!asked.isDone()) {
                return;
            }
            Optional<Way> answer = asked.join();
            asked = null;
            if (answer.isEmpty()) {
                askAgainAt = fix.atMs() + checks.offRouteFor().toMillis();   // no map, no judgement
            } else {
                compare(answer.get(), fix, found);
            }
        }
        if (way == null) {
            ask(fix);
            return;
        }
        Way.Place place = way.place(fix.at(), ahead);
        if (place.off() <= checks.offRouteMeters()) {
            offSince = 0;
            worse = 0;
            ahead = place.remaining();
            fewest = Math.min(fewest, ahead);
            return;
        }
        if (offSince == 0) {
            offSince = fix.atMs();
        }
        if (fix.atMs() - offSince >= checks.offRouteFor().toMillis()) {
            ask(fix);
        }
    }

    private void ask(Fix fix) {
        if (asked == null && fix.atMs() >= askAgainAt) {
            asked = map.apply(fix.at());
        }
    }

    /** @param now the way from where the car is */
    private void compare(Way now, Fix fix, List<Finding> found) {
        double more = now.length() - fewest;
        if (way == null || more <= Math.max(checks.detourMeters(), fewest * checks.detourPercent() / 100)) {
            fewest = way == null ? now.length() : Math.min(fewest, now.length());
            take(now);   // the ride has just begun, or this is another good way
        } else if (worse == 0 || now.length() < worse - FURTHER) {
            worse = now.length();   // much longer. A wrong turn, and now on the way back? Looked at again
            worseSince = fix.atMs();
            askAgainAt = fix.atMs() + checks.offRouteFor().toMillis();
        } else if (now.length() <= worse + FURTHER && fix.atMs() - worseSince < 2 * checks.longStop().toMillis()) {
            askAgainAt = fix.atMs() + checks.offRouteFor().toMillis();   // it stands there, or looks for a place to turn
        } else {
            found.add(new Finding(CaseKind.ROUTE_LEFT, fix.at(), offSince, (int) more));
            fewest = now.length();   // the next one only if it goes on like this
            take(now);
        }
    }

    private void take(Way now) {
        way = now;
        ahead = now.length();
        offSince = 0;
        worse = 0;
    }
}
