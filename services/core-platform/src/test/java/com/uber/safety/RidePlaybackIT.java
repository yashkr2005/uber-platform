package com.uber.safety;

import com.uber.routing.GeoPoint;
import com.uber.routing.Routes;
import com.uber.safety.RideMonitor.Finding;
import com.uber.safety.RideMonitor.Fix;
import com.uber.safety.SafetyProperties.Checks;
import com.uber.support.SmallCity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;

import static com.uber.support.SmallCity.crossing;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hundreds of rides played back, each a little different, with the real map service: no
 * normal one may lead to a question, and every dangerous one must be found in time.
 */
class RidePlaybackIT {

    static final Checks CHECKS = new Checks(60, Duration.ofMinutes(5), 300, 300, Duration.ofSeconds(60), 1500, 15,
            4, 5, Duration.ofSeconds(45), Duration.ofSeconds(60));
    private static final int EACH = 60;

    private static Routes routes;

    @BeforeAll
    static void start() {
        SmallCity.start();
        routes = SmallCity.routes(Duration.ofSeconds(3));
    }

    /** What the monitor says to a ride, and when. */
    private record Heard(Finding finding, long atMs) {
    }

    private static List<Heard> play(Drive drive, GeoPoint drop) {
        RideMonitor monitor = new RideMonitor(drop, CHECKS, from -> CompletableFuture.completedFuture(routes.line(from, drop).map(Way::new)));
        List<Heard> heard = new ArrayList<>();
        for (int i = 0; i < drive.fixes.size(); i++) {
            Fix fix = drive.fixes.get(i);
            monitor.next(fix).forEach(f -> heard.add(new Heard(f, fix.atMs())));
            long next = i + 1 < drive.fixes.size() ? drive.fixes.get(i + 1).atMs() : drive.now;
            for (long clock = fix.atMs() + 5_000; clock < next; clock += 5_000) {   // RideWatch asks every five seconds
                long at = clock;
                monitor.silence(clock).ifPresent(f -> heard.add(new Heard(f, at)));
            }
        }
        return heard;
    }

    /** From here to there, turning wherever the driver likes: nearly never the way the map would take. */
    private static void anyWay(Drive drive, Random random, int row, int col, int toRow, int toCol, Runnable atCrossing) {
        while (row != toRow || col != toCol) {
            if (row != toRow && (col == toCol || random.nextBoolean())) {
                row += Integer.signum(toRow - row);
            } else {
                col += Integer.signum(toCol - col);
            }
            drive.to(row, col);
            atCrossing.run();
        }
    }

    private record Trip(int row, int col, int toRow, int toCol) {
        static Trip any(Random random) {
            Trip trip;
            do {
                trip = new Trip(random.nextInt(2, 10), random.nextInt(2, 10), random.nextInt(2, 10), random.nextInt(2, 10));
            } while (Math.abs(trip.row - trip.toRow) + Math.abs(trip.col - trip.toCol) < 4);
            return trip;
        }

        GeoPoint drop() {
            return crossing(toRow, toCol);
        }
    }

    private interface Story {
        void drive(Drive drive, Random random, Trip trip);
    }

    private static List<String> tell(String name, Story story, CaseKind expected, int withinSeconds) {
        List<String> wrong = new ArrayList<>();
        for (int i = 0; i < EACH; i++) {
            Random random = new Random(name.hashCode() * 1000L + i);
            Trip trip = Trip.any(random);
            Drive drive = new Drive(random, crossing(trip.row, trip.col)).speed(6 + random.nextInt(9)).noise(4 + random.nextInt(12));
            story.drive(drive, random, trip);
            List<Heard> heard = play(drive, trip.drop());
            boolean right = expected == null ? heard.isEmpty() : !heard.isEmpty() && heard.getFirst().finding().kind() == expected
                    && heard.getFirst().atMs() - danger <= withinSeconds * 1000L && heard.getFirst().atMs() >= danger;
            if (!right) {
                wrong.add(name + " #" + i + " " + trip + ": " + heard + (expected == null ? "" : ", danger at " + danger + ", positions until " + drive.now));
            }
        }
        return wrong;
    }

    /** When it became dangerous in the ride that is being made up. */
    private static long danger;

    @Test
    void nobodyIsAskedDuringANormalRide() {
        List<String> wrong = new ArrayList<>();
        wrong.addAll(tell("red lights", (drive, random, t) -> {
            anyWay(drive, random, t.row, t.col, t.toRow, t.toCol, () -> drive.stand(random.nextInt(120)));
            drive.stand(30);
        }, null, 0));
        wrong.addAll(tell("a traffic jam that moves a little every four minutes", (drive, random, t) -> {
            GeoPoint goal = crossing(t.row, t.col + (t.toCol > t.col ? 1 : -1));
            GeoPoint from = drive.place();
            for (int i = 1; i <= 5; i++) {
                double share = i / 5.0;
                drive.to(new GeoPoint(from.lat() + (goal.lat() - from.lat()) * share, from.lng() + (goal.lng() - from.lng()) * share)).stand(240);
            }
            anyWay(drive, random, t.row, t.col + (t.toCol > t.col ? 1 : -1), t.toRow, t.toCol, () -> { });
        }, null, 0));
        wrong.addAll(tell("the phone falls down, or a pothole", (drive, random, t) ->
                anyWay(drive, random, t.row, t.col, t.toRow, t.toCol, () -> drive.impact(4 + random.nextInt(6))), null, 0));
        wrong.addAll(tell("the phone falls down at a red light", (drive, random, t) ->
                anyWay(drive, random, t.row, t.col, t.toRow, t.toCol, () -> drive.stand(60).impact(8).stand(80)), null, 0));
        wrong.addAll(tell("a wrong turn, two blocks, and back", (drive, random, t) -> {
            int away = t.toRow > t.row ? -1 : 1;
            drive.to(t.row + away, t.col).to(t.row + 2 * away, t.col).to(t.row, t.col);
            anyWay(drive, random, t.row, t.col, t.toRow, t.toCol, () -> { });
        }, null, 0));
        wrong.addAll(tell("no network for three minutes", (drive, random, t) -> {
            drive.to(t.row, t.col + (t.toCol > t.col ? 1 : -1)).silent(180);
            anyWay(drive, random, t.row, t.col + (t.toCol > t.col ? 1 : -1), t.toRow, t.toCol, () -> { });
        }, null, 0));
        wrong.addAll(tell("there, and the goodbye takes ten minutes", (drive, random, t) -> {
            anyWay(drive, random, t.row, t.col, t.toRow, t.toCol, () -> { });
            drive.stand(600);
        }, null, 0));
        wrong.addAll(tell("between high houses, 80 m wrong", (drive, random, t) -> {
            drive.noise(40);
            anyWay(drive, random, t.row, t.col, t.toRow, t.toCol, () -> drive.stand(random.nextInt(60)));
        }, null, 0));
        assertThat(wrong).as("of " + 8 * EACH + " normal rides").isEmpty();
    }

    @Test
    void everyDangerousRideIsFound() {
        List<String> wrong = new ArrayList<>();
        wrong.addAll(tell("a crash", (drive, random, t) -> {
            drive.to(t.row, t.col + (t.toCol > t.col ? 1 : -1)).to(new GeoPoint(drive.place().lat() + 0.002, drive.place().lng()));
            danger = drive.now;
            drive.impact(5 + random.nextInt(20)).stand(180);
        }, CaseKind.POSSIBLE_CRASH, 60));
        wrong.addAll(tell("a crash that also breaks the phone", (drive, random, t) -> {
            drive.to(t.row, t.col + (t.toCol > t.col ? 1 : -1)).to(new GeoPoint(drive.place().lat() + 0.002, drive.place().lng()));
            danger = drive.now;
            drive.impact(5 + random.nextInt(20)).stand(4).silent(300);
        }, CaseKind.POSSIBLE_CRASH, 75));
        wrong.addAll(tell("somewhere else", (drive, random, t) -> {
            int away = t.toRow >= t.row ? -1 : 1;
            int row = t.row;
            danger = drive.now;
            // To the edge of the city, and along it, away from the destination.
            while (row + away >= 0 && row + away < SmallCity.SIZE) {
                row += away;
                drive.to(row, t.col);
            }
            int col = t.col;
            int side = t.toCol >= t.col ? -1 : 1;
            while (col + side >= 0 && col + side < SmallCity.SIZE) {
                col += side;
                drive.to(row, col);
            }
            drive.stand(200).to(row, col - side).stand(200).to(row, col).stand(200).to(row, col - side).stand(290);
        }, CaseKind.ROUTE_LEFT, 960));
        wrong.addAll(tell("a stop at a lonely place", (drive, random, t) -> {
            drive.to(new GeoPoint(drive.place().lat(), drive.place().lng() + (t.toCol > t.col ? 1 : -1) * SmallCity.STEP / 2));
            danger = drive.now;
            drive.stand(400);
        }, CaseKind.LONG_STOP, 310));
        wrong.addAll(tell("a stop between high houses", (drive, random, t) -> {
            drive.noise(30).to(new GeoPoint(drive.place().lat(), drive.place().lng() + (t.toCol > t.col ? 1 : -1) * SmallCity.STEP / 2));
            danger = drive.now;
            drive.stand(400);
        }, CaseKind.LONG_STOP, 330));
        wrong.addAll(tell("a crash between high houses", (drive, random, t) -> {
            drive.noise(30).to(t.row, t.col + (t.toCol > t.col ? 1 : -1)).to(new GeoPoint(drive.place().lat() + 0.002, drive.place().lng()));
            danger = drive.now;
            drive.impact(5 + random.nextInt(20)).stand(180);
        }, CaseKind.POSSIBLE_CRASH, 60));
        assertThat(wrong).as("of " + 6 * EACH + " dangerous rides").isEmpty();
    }
}
