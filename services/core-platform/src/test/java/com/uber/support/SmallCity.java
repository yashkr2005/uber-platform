package com.uber.support;

import com.uber.common.resilience.CircuitBreakers;
import com.uber.routing.GeoPoint;
import com.uber.routing.Routes;
import com.uber.routing.RoutingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

/**
 * The real OSRM (the image of infra/docker-compose.yml) with a small made-up map: a grid of
 * 12 by 12 streets around MG Road, and one road far away that nothing leads to. Started once,
 * for all tests that need streets.
 */
public final class SmallCity {

    public static final double SOUTH = 12.95;
    public static final double WEST = 77.57;
    public static final double STEP = 0.005;   // a crossing every 550 m
    public static final int SIZE = 12;
    public static final GeoPoint FAR_AWAY = new GeoPoint(13.20, 77.70);

    private static GenericContainer<?> osrm;

    private SmallCity() {
    }

    public static GeoPoint crossing(int row, int col) {
        return new GeoPoint(SOUTH + row * STEP, WEST + col * STEP);
    }

    /** Testcontainers removes it when the JVM exits. */
    public static synchronized GenericContainer<?> start() {
        if (osrm == null) {
            osrm = new GenericContainer<>(StackImages.of("ghcr.io/project-osrm/osrm-backend"))
                    .withCopyToContainer(Transferable.of(map()), "/tmp/map.osm")
                    .withCommand("sh", "-c", "cd /tmp && osrm-extract -p /opt/car.lua map.osm && osrm-partition map.osrm "
                            + "&& osrm-customize map.osrm && exec osrm-routed --algorithm mld map.osrm")
                    .withExposedPorts(5000)
                    .waitingFor(Wait.forLogMessage(".*running and waiting for requests.*", 1));
            osrm.start();
            // The first questions of a cold program load classes and can take longer than the time limit of 150 ms.
            Routes routes = routes(Duration.ofMillis(150));
            Road.await("a route in time", () -> !routes.between(crossing(0, 0), crossing(0, 1)).estimated());
            Road.await("a table in time", () -> routes.durationsTo(crossing(0, 0), List.of(FAR_AWAY)).getFirst() == null);
        }
        return osrm;
    }

    /** Without a memory, so that every call reaches the map service. */
    public static Routes routes(Duration timeout) {
        FakeRedis redis = new FakeRedis();
        redis.mode = FakeRedis.Mode.FORGETS;
        return new Routes(new RoutingProperties(URI.create("http://" + start().getHost() + ":" + osrm.getMappedPort(5000)),
                timeout, 64, 1000, new RoutingProperties.Area(77.30, 12.70, 77.90, 13.35), "BLR",
                new RoutingProperties.Cache(Duration.ofNanos(1), 100, Duration.ofMinutes(5), Duration.ofMillis(50)),
                new CircuitBreakers.Settings(50, Duration.ofSeconds(5), 10, Duration.ofSeconds(5), 3)), JsonMapper.builder().build(), redis.template(),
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
                nodes.append(node(1 + row * SIZE + col, crossing(row, col)));
                eastWest.append("<nd ref=\"").append(1 + row * SIZE + col).append("\"/>");
                northSouth.append("<nd ref=\"").append(1 + col * SIZE + row).append("\"/>");
            }
            streets.append(street(1000 + row, eastWest)).append(street(2000 + row, northSouth));
        }
        nodes.append(node(9001, FAR_AWAY)).append(node(9002, new GeoPoint(FAR_AWAY.lat() + 0.001, FAR_AWAY.lng() + 0.001)));
        streets.append(street(9000, "<nd ref=\"9001\"/><nd ref=\"9002\"/>"));
        return "<?xml version=\"1.0\"?><osm version=\"0.6\">" + nodes + streets + "</osm>";
    }

    private static String node(int id, GeoPoint at) {
        return String.format(Locale.ROOT, "<node id=\"%d\" version=\"1\" lat=\"%.6f\" lon=\"%.6f\"/>", id, at.lat(), at.lng());
    }

    private static String street(int id, CharSequence points) {
        return "<way id=\"" + id + "\" version=\"1\">" + points + "<tag k=\"highway\" v=\"residential\"/></way>";
    }
}
