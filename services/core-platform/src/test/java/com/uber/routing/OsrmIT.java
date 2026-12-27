package com.uber.routing;

import com.uber.common.web.ApiException;
import com.uber.support.SmallCity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static com.uber.support.SmallCity.SOUTH;
import static com.uber.support.SmallCity.STEP;
import static com.uber.support.SmallCity.WEST;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The route client against the real OSRM, with the streets of {@link SmallCity}. Proves
 * what a fake cannot: that OSRM understands the request, and which codes it really
 * answers with.
 */
class OsrmIT {

    @BeforeAll
    static void start() {
        SmallCity.start();
    }

    @Test
    void theRealMapServiceUnderstandsUs() {
        Routes routes = routes();
        // 4 blocks east and 3 north: along the streets, not through the houses.
        Route route = routes.between(new GeoPoint(SOUTH, WEST), new GeoPoint(SOUTH + 3 * STEP, WEST + 4 * STEP));
        assertThat(route.estimated()).isFalse();
        assertThat(route.distanceMeters()).isBetween(3_800L, 3_900L);
        assertThat(route.durationSeconds()).isBetween(200L, 800L);

        assertThatThrownBy(() -> routes.between(new GeoPoint(SOUTH, WEST), new GeoPoint(13.20, 77.70)))
                .as("a road nothing leads to").isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("NO_ROUTE"));
        assertThatThrownBy(() -> routes.between(new GeoPoint(SOUTH, WEST), new GeoPoint(12.75, 77.80)))
                .as("20 km from any road; without radiuses OSRM would answer \"Ok\"")
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("NO_ROUTE"));
    }

    /** The nearest driver in a straight line is not always the first one there. */
    @Test
    void theRealMapServiceComparesSeveralCars() {
        GeoPoint pickup = new GeoPoint(SOUTH, WEST);
        List<Long> seconds = routes().durationsTo(pickup, List.of(new GeoPoint(SOUTH, WEST + STEP), new GeoPoint(SOUTH + 3 * STEP, WEST + 4 * STEP),
                new GeoPoint(13.20, 77.70), pickup));
        assertThat(seconds).hasSize(4);
        assertThat(seconds.get(0)).isBetween(20L, 200L);
        assertThat(seconds.get(1)).isGreaterThan(3 * seconds.get(0));
        assertThat(seconds.get(2)).as("on a road nothing leads to").isNull();
        assertThat(seconds.get(3)).isZero();
    }

    @Test
    void frozenItCostsNoMoreThanTheTimeLimitAndThenNothing() {
        Routes routes = routes();
        GeoPoint from = new GeoPoint(SOUTH, WEST);
        GeoPoint to = new GeoPoint(SOUTH + 3 * STEP, WEST + 4 * STEP);
        assertThat(routes.between(from, to).estimated()).isFalse();
        SmallCity.start().getDockerClient().pauseContainerCmd(SmallCity.start().getContainerId()).exec();
        try {
            List<Long> frozen = new ArrayList<>();
            for (int i = 0; i < 25; i++) {
                long started = System.nanoTime();
                assertThat(routes.between(from, to).estimated()).isTrue();
                long millis = (System.nanoTime() - started) / 1_000_000;
                if (i < 20) {
                    frozen.add(millis);
                } else {
                    assertThat(millis).as("call " + i + ", with an open breaker").isLessThan(20);
                }
            }
            // The first one also loads classes, and a busy computer may be late now and then. The limit itself is 150 ms.
            frozen.sort(null);
            assertThat(frozen.get(17)).as("" + frozen).isLessThan(250);
            assertThat(frozen.getLast()).as("" + frozen).isLessThan(1_000);
        } finally {
            SmallCity.start().getDockerClient().unpauseContainerCmd(SmallCity.start().getContainerId()).exec();
        }
    }

    /** The way as a line: corner to corner, and as long as the route itself. */
    @Test
    void theRealMapServiceDrawsTheWay() {
        GeoPoint to = new GeoPoint(SOUTH + 3 * STEP, WEST + 4 * STEP);
        List<GeoPoint> line = routes().line(new GeoPoint(SOUTH, WEST), to).orElseThrow();
        assertThat(Routes.meters(line.getFirst(), new GeoPoint(SOUTH, WEST))).isLessThan(5);
        assertThat(Routes.meters(line.getLast(), to)).isLessThan(5);
        double length = 0;
        for (int i = 1; i < line.size(); i++) {
            length += Routes.meters(line.get(i - 1), line.get(i));
        }
        assertThat(length).isBetween(3_800.0, 3_900.0);
        assertThat(routes().line(new GeoPoint(13.20, 77.70), to)).as("nothing leads there").isEmpty();
        assertThat(routes().line(new GeoPoint(12.94, 77.57), to)).as("a car 1.1 km from any road is taken to the nearest one").isPresent();
    }

    private static Routes routes() {
        return SmallCity.routes(Duration.ofMillis(150));
    }
}
