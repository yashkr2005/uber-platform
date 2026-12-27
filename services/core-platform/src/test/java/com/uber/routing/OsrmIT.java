package com.uber.routing;

import com.uber.common.resilience.CircuitBreakers;
import com.uber.common.web.ApiException;
import com.uber.support.FakeRedis;
import com.uber.support.Road;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The route client against the real OSRM (the image of infra/docker-compose.yml),
 * with a small made-up map: a grid of streets around MG Road, and one road far
 * away that nothing leads to. Proves what a fake cannot: that OSRM understands
 * the request, and which codes it really answers with.
 */
class OsrmIT {

    private static final double SOUTH = 12.95;
    private static final double WEST = 77.57;
    private static final double STEP = 0.005;   // a crossing every 550 m
    private static final int SIZE = 12;

    private static final GenericContainer<?> OSRM = new GenericContainer<>("ghcr.io/project-osrm/osrm-backend:v26.11.0-debian")
            .withCopyToContainer(Transferable.of(map()), "/tmp/map.osm")
            .withCommand("sh", "-c", "cd /tmp && osrm-extract -p /opt/car.lua map.osm && osrm-partition map.osrm "
                    + "&& osrm-customize map.osrm && exec osrm-routed --algorithm mld map.osrm")
            .withExposedPorts(5000)
            .waitingFor(Wait.forLogMessage(".*running and waiting for requests.*", 1));

    @BeforeAll
    static void start() {
        OSRM.start();
        // The first questions of a cold program load classes and can take longer than the time limit of 150 ms.
        GeoPoint corner = new GeoPoint(SOUTH, WEST);
        Road.await("a route in time", () -> !routes().between(corner, new GeoPoint(SOUTH, WEST + STEP)).estimated());
        Road.await("a table in time", () -> routes().durationsTo(corner, List.of(new GeoPoint(13.20, 77.70))).getFirst() == null);
    }

    @AfterAll
    static void stop() {
        OSRM.stop();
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
        OSRM.getDockerClient().pauseContainerCmd(OSRM.getContainerId()).exec();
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
            OSRM.getDockerClient().unpauseContainerCmd(OSRM.getContainerId()).exec();
        }
    }

    /** Without a memory, so that every call reaches the map service. */
    private static Routes routes() {
        FakeRedis redis = new FakeRedis();
        redis.mode = FakeRedis.Mode.FORGETS;
        return new Routes(new RoutingProperties(URI.create("http://" + OSRM.getHost() + ":" + OSRM.getMappedPort(5000)),
                Duration.ofMillis(150), 64, 1000, new RoutingProperties.Area(77.30, 12.70, 77.90, 13.35), "BLR",
                new RoutingProperties.Cache(Duration.ofNanos(1), 100, Duration.ofMinutes(5), Duration.ofMillis(50)),
                new CircuitBreakers.Settings(50, 20, 10, Duration.ofSeconds(5), 3)), JsonMapper.builder().build(), redis.template(),
                new SimpleMeterRegistry());
    }

    /** OpenStreetMap's own format: points, and streets as lists of points. */
    private static String map() {
        StringBuilder nodes = new StringBuilder();
        StringBuilder streets = new StringBuilder();
        for (int row = 0; row < SIZE; row++) {
            StringBuilder eastWest = new StringBuilder();
            StringBuilder northSouth = new StringBuilder();
            for (int col = 0; col < SIZE; col++) {
                nodes.append(node(1 + row * SIZE + col, SOUTH + row * STEP, WEST + col * STEP));
                eastWest.append("<nd ref=\"").append(1 + row * SIZE + col).append("\"/>");
                northSouth.append("<nd ref=\"").append(1 + col * SIZE + row).append("\"/>");
            }
            streets.append(street(1000 + row, eastWest)).append(street(2000 + row, northSouth));
        }
        nodes.append(node(9001, 13.20, 77.70)).append(node(9002, 13.201, 77.701));
        streets.append(street(9000, "<nd ref=\"9001\"/><nd ref=\"9002\"/>"));
        return "<?xml version=\"1.0\"?><osm version=\"0.6\">" + nodes + streets + "</osm>";
    }

    private static String node(int id, double lat, double lng) {
        return String.format(Locale.ROOT, "<node id=\"%d\" version=\"1\" lat=\"%.6f\" lon=\"%.6f\"/>", id, lat, lng);
    }

    private static String street(int id, CharSequence points) {
        return "<way id=\"" + id + "\" version=\"1\">" + points + "<tag k=\"highway\" v=\"residential\"/></way>";
    }
}
