package com.uber.safety;

import com.uber.routing.GeoPoint;
import com.uber.safety.RideMonitor.Finding;
import com.uber.safety.RideMonitor.Fix;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/** The limits, one by one, without a map service: a straight road to the east. Whole rides are in {@link RidePlaybackIT}. */
class RideMonitorTest {

    private static final long T = 1_798_300_000_000L;
    private static final GeoPoint DROP = at(10_000, 0);

    private final List<GeoPoint> asked = new ArrayList<>();
    private Function<GeoPoint, CompletableFuture<Optional<Way>>> map = from -> {
        asked.add(from);
        return CompletableFuture.completedFuture(Optional.of(new Way(List.of(from, DROP))));
    };
    private final RideMonitor monitor = new RideMonitor(DROP, RidePlaybackIT.CHECKS, from -> map.apply(from));
    private final List<Finding> found = new ArrayList<>();

    private static GeoPoint at(double east, double north) {
        return new GeoPoint(12.97 + north / 111_195, 77.50 + east / (111_195 * Math.cos(Math.toRadians(12.97))));
    }

    private void fix(long second, double east, double north, double speed, Double impact) {
        found.addAll(monitor.next(new Fix(T + second * 1000, at(east, north), speed, 5.0, impact)));
    }

    private void stands(long from, long to, double east) {
        for (long second = from; second <= to; second += 4) {
            fix(second, east, 0, 0, null);
        }
    }

    @Test
    void aStopIsLongAfterFiveMinutesAndSaidOnce() {
        stands(0, 296, 3_000);
        assertThat(found).isEmpty();
        stands(300, 900, 3_000);
        assertThat(found).extracting(Finding::kind).containsExactly(CaseKind.LONG_STOP);
        assertThat(found.getFirst().sinceMs()).isEqualTo(T);
        for (int i = 1; i < 10; i++) {   // it drives on, and stops again
            fix(900 + i * 4, 3_000 + i * 40, 0, 10, null);
        }
        stands(940, 1_260, 3_400);
        assertThat(found).extracting(Finding::kind).as("the next stop is another one").containsExactly(CaseKind.LONG_STOP, CaseKind.LONG_STOP);
    }

    @Test
    void atTheDestinationItMayStand() {
        stands(0, 900, 9_800);
        assertThat(found).isEmpty();
    }

    @Test
    void onePositionThatIsWrongIsNoMovement() {
        stands(0, 100, 3_000);
        fix(104, 3_900, 700, 0, null);
        fix(108, 3_900, 700, 0, null);
        stands(112, 300, 3_000);
        assertThat(found).extracting(Finding::kind).containsExactly(CaseKind.LONG_STOP);
    }

    @Test
    void anImpactCountsOnlyIfTheCarWasDrivingAndThenStands() {
        fix(0, 3_000, 0, 12, null);
        fix(4, 3_030, 0, 0, 3.9);
        stands(8, 80, 3_030);
        assertThat(found).as("3.9 g is a pothole").isEmpty();
        fix(84, 3_030, 0, 0, 9.0);
        stands(88, 160, 3_030);
        assertThat(found).as("a phone that falls down in a standing car").isEmpty();
        fix(164, 3_100, 0, 12, null);
        fix(168, 3_130, 0, 12, 9.0);
        for (int i = 1; i <= 20; i++) {
            fix(168 + i * 4, 3_130 + i * 45, 0, 12, null);
        }
        assertThat(found).as("drives on").isEmpty();
        fix(252, 4_050, 0, 2, 4.0);
        stands(256, 292, 4_055);
        assertThat(found).as("40 seconds").isEmpty();
        stands(296, 300, 4_055);
        assertThat(found).extracting(Finding::kind).containsExactly(CaseKind.POSSIBLE_CRASH);
        assertThat(found.getFirst().sinceMs()).isEqualTo(T + 252_000);
        stands(304, 400, 4_055);
        assertThat(found).as("once").hasSize(1);
    }

    @Test
    void silenceIsOnlyAnAnswerAfterAnImpact() {
        fix(0, 3_000, 0, 12, null);
        assertThat(monitor.silence(T + 600_000)).as("a tunnel; SilentRides looks after that").isEmpty();
        fix(4, 3_050, 0, 12, 9.0);
        assertThat(monitor.silence(T + 4_000 + 59_999)).isEmpty();
        assertThat(monitor.silence(T + 4_000 + 60_000)).get().extracting(Finding::kind).isEqualTo(CaseKind.POSSIBLE_CRASH);
        assertThat(monitor.silence(T + 4_000 + 70_000)).as("once").isEmpty();
    }

    @Test
    void aPositionThatComesTwiceOrTooLateIsIgnored() {
        stands(0, 200, 3_000);
        fix(8, 9_000, 0, 12, 9.0);
        fix(200, 9_000, 0, 12, 9.0);
        stands(204, 300, 3_000);
        assertThat(found).extracting(Finding::kind).containsExactly(CaseKind.LONG_STOP);
        assertThat(monitor.lastAtMs()).isEqualTo(T + 300_000);
    }

    @Test
    void theMapIsAskedOnceAtTheBeginningAndAgainOnlyAwayFromTheLine() {
        for (int i = 0; i < 100; i++) {
            fix(i * 4, i * 40, i % 2 == 0 ? 0 : 290, 10, null);
        }
        assertThat(asked).as("290 m beside the line is still the same way").hasSize(1);
        for (int i = 0; i <= 14; i++) {
            fix(400 + i * 4, 4_000 + i * 40, 310, 10, null);
        }
        assertThat(asked).as("56 seconds away from it").hasSize(1);
        fix(460, 4_600, 310, 10, null);
        assertThat(asked).hasSize(2);
        assertThat(found).isEmpty();
    }

    /** The car drives back where it came from, 40 metres every four seconds. */
    private void theWrongWay(int positions) {
        fix(0, 3_000, 0, 10, null);
        for (int i = 1; i <= positions; i++) {
            fix(i * 4, 3_000 - i * 40, 0, 10, null);
        }
    }

    @Test
    void theOtherWayIsNoticedButNotTheFirstTurn() {
        theWrongWay(55);
        assertThat(asked).as("the map was asked at the start, and twice on the way back").hasSize(3);
        assertThat(found).as("2.2 km back: much longer, but seen only once. It may be turning round").isEmpty();
        theWrongWay(100);
        assertThat(found).extracting(Finding::kind).first().isEqualTo(CaseKind.ROUTE_LEFT);
        assertThat(found.getFirst().meters()).isGreaterThan(1_500);
    }

    @Test
    void withoutAMapNobodyIsAccused() {
        map = from -> {
            asked.add(from);
            return CompletableFuture.completedFuture(Optional.empty());
        };
        theWrongWay(100);
        assertThat(found).isEmpty();
        assertThat(asked).as("asked again once a minute, not with every position").hasSizeBetween(5, 8);
    }

    @Test
    void aSlowMapHoldsNothingUp() {
        CompletableFuture<Optional<Way>> later = new CompletableFuture<>();
        map = from -> {
            asked.add(from);
            return later;
        };
        stands(0, 300, 3_000);
        assertThat(asked).hasSize(1);
        assertThat(found).as("the other checks go on").extracting(Finding::kind).containsExactly(CaseKind.LONG_STOP);
    }

    @Test
    void aVeryInaccuratePositionSaysNothingAboutTheWay() {
        fix(0, 3_000, 0, 10, null);
        for (int i = 1; i <= 100; i++) {
            found.addAll(monitor.next(new Fix(T + i * 4_000L, at(3_000 - i * 40, 5_000), 10.0, 150.0, null)));
        }
        assertThat(found).isEmpty();
        assertThat(asked).hasSize(1);
    }
}
