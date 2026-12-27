package com.uber.routing;

import com.uber.common.resilience.CircuitBreakers;
import com.uber.common.web.ApiException;
import com.uber.support.FakeRedis;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The route client against a map service that answers, lies, hangs and dies. */
class RoutesTest {

    private static final GeoPoint MG_ROAD = new GeoPoint(12.9716, 77.5946);
    private static final GeoPoint AIRPORT = new GeoPoint(13.1989, 77.7066);
    private static final String OK = "{\"code\":\"Ok\",\"routes\":[{\"legs\":[],\"distance\":34415.9,\"duration\":2207.2}],\"waypoints\":[]}";

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private FakeOsrm osrm;

    @BeforeEach
    void start() throws IOException {
        osrm = new FakeOsrm();
    }

    @AfterEach
    void stop() throws IOException {
        osrm.close();
    }

    @Test
    void theRoadIsAskedWithTheLongitudeFirstAndASnapLimit() {
        osrm.answer = http(200, OK);
        assertThat(routes(64).between(MG_ROAD, AIRPORT)).isEqualTo(new Route(34416, 2207, false));
        assertThat(osrm.requests).containsExactly("GET /route/v1/driving/77.594600,12.971600;77.706600,13.198900"
                + "?overview=false&steps=false&generate_hints=false&radiuses=1000;1000 HTTP/1.1");
        assertThat(count("road")).isEqualTo(1);
    }

    /** In many locales String.format writes 12,97 or other digits: the request would mean something else. */
    @ParameterizedTest
    @ValueSource(strings = {"de-DE", "ar-EG", "hi-IN-u-nu-deva"})
    void theServersLanguageDoesNotChangeTheRequest(String language) {
        Locale before = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag(language));
        try {
            osrm.answer = http(200, OK);
            routes(64).between(MG_ROAD, AIRPORT);
            assertThat(osrm.requests.getFirst()).contains("/77.594600,12.971600;77.706600,13.198900?");
        } finally {
            Locale.setDefault(before);
        }
    }

    /**
     * "There is no way" is an answer. It must reach the rider, and a hundred
     * riders tapping on a lake must not open the breaker for everybody else.
     */
    @ParameterizedTest
    @ValueSource(strings = {"NoRoute", "NoSegment"})
    void noWayIsAnAnswerNotAnOutage(String code) {
        Routes routes = routes(64);
        osrm.answer = http(400, "{\"code\":\"" + code + "\",\"message\":\"...\"}");
        for (int i = 0; i < 100; i++) {
            assertThatThrownBy(() -> routes.between(MG_ROAD, AIRPORT)).isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.status().value()).isEqualTo(422);
                assertThat(e.code()).isEqualTo("NO_ROUTE");
            });
        }
        osrm.answer = http(200, OK);
        assertThat(routes.between(MG_ROAD, AIRPORT).estimated()).isFalse();
    }

    @Test
    void outsideTheCityNobodyIsAsked() {
        assertThatThrownBy(() -> routes(64).between(new GeoPoint(28.6139, 77.2090), AIRPORT))   // Delhi
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("OUTSIDE_SERVICE_AREA"));
        assertThat(osrm.requests).isEmpty();
    }

    @Test
    void aPositionThatDoesNotExistIsRefused() {
        for (double[] p : new double[][]{{Double.NaN, 77}, {12, Double.NaN}, {90.1, 77}, {-91, 77}, {12, 181},
                {Double.POSITIVE_INFINITY, 77}}) {
            assertThatThrownBy(() -> new GeoPoint(p[0], p[1])).isInstanceOfSatisfying(ApiException.class,
                    e -> assertThat(e.code()).isEqualTo("INVALID_LOCATION"));
        }
    }

    /** Frozen, or sending a byte now and then: a timeout per read would never end the second one. */
    @ParameterizedTest
    @ValueSource(strings = {"silent", "drip"})
    void aSlowMapServiceCostsAtMostTheTimeLimit(String how) {
        osrm.answer = how.equals("silent") ? FakeOsrm.SILENT : FakeOsrm.DRIP;
        Routes routes = routes(64);
        routes.between(MG_ROAD, AIRPORT);   // the first call also loads classes
        long started = System.nanoTime();
        Route route = routes.between(MG_ROAD, AIRPORT);
        assertThat((System.nanoTime() - started) / 1_000_000).as("200 for the map, at most 50 for the cache, 50 for a busy test machine")
                .isBetween(190L, 300L);
        assertThat(route.estimated()).isTrue();
        assertThat(count("timeout")).isEqualTo(2);
    }

    /** Spring calls it when the app has started and before the pod says "ready". */
    @Test
    void aNewPodAsksOnceBeforeItGetsRequests() {
        for (String answer : List.of(http(200, OK), FakeOsrm.SILENT)) {
            osrm.answer = answer;
            osrm.requests.clear();
            Routes routes = routes(64);
            try (var spring = new AnnotationConfigApplicationContext()) {
                spring.registerBean(Routes.class, () -> routes);
                spring.refresh();
                spring.publishEvent(new ApplicationStartedEvent(new SpringApplication(), new String[0], spring, Duration.ZERO));
            }
            assertThat(osrm.requests).as("a slow one is asked three times, then the pod starts anyway")
                    .hasSize(answer.equals(FakeOsrm.SILENT) ? 3 : 1);
        }
        assertThat(count("timeout")).as("nobody waited for a route").isZero();
    }

    @Test
    void anythingButAnAnswerOfOsrmBecomesAnEstimate() {
        for (String answer : List.of(
                http(200, "<html>captive portal</html>"),
                http(200, "{\"code\":\"Ok\",\"routes\":[]}"),
                http(200, "{\"code\":\"Ok\",\"routes\":[{\"distance\":-5,\"duration\":1}]}"),
                http(200, "{\"code\":\"Ok\",\"routes\":[{\"duration\":1}]}"),
                http(200, "null"),
                http(400, "{\"code\":\"InvalidValue\"}"),
                http(500, OK),
                http(200, OK.replace("[]", "[\"" + "x".repeat(20_000) + "\"]")),   // far too long
                "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:1/\r\nContent-Length: 0\r\n\r\n",
                "not even HTTP\r\n\r\n")) {
            osrm.answer = answer;
            assertThat(routes(64).between(MG_ROAD, AIRPORT).estimated()).as(answer.substring(0, Math.min(90, answer.length()))).isTrue();
        }
        assertThat(count("error")).isEqualTo(10);
    }

    @Test
    void anOutageOpensTheBreakerAndItClosesByItself() throws Exception {
        Routes routes = routes(64);
        osrm.answer = http(500, "");
        for (int i = 0; i < 20; i++) {
            assertThat(routes.between(MG_ROAD, AIRPORT).estimated()).isTrue();
        }
        assertThat(osrm.requests).as("after 10 failures nobody asks any more").hasSize(10);
        assertThat(count("circuit_open")).isEqualTo(10);
        assertThat(meters.get("osrm.circuit.state").gauge().value()).isEqualTo(1);

        osrm.answer = http(200, OK);
        Thread.sleep(1_050);   // wait-in-open-state is 1 s here
        for (int i = 0; i < 3; i++) {
            assertThat(routes.between(MG_ROAD, AIRPORT).estimated()).isFalse();
        }
        assertThat(meters.get("osrm.circuit.state").gauge().value()).isZero();
    }

    /** 200 riders at once and a frozen map service: 8 wait, the others get their estimate at once. */
    @Test
    void onlySoManyCallsWaitAtTheSameTime() throws Exception {
        osrm.answer = FakeOsrm.SILENT;
        Routes routes = routes(8);
        int riders = 200;
        CountDownLatch ready = new CountDownLatch(riders);
        CountDownLatch go = new CountDownLatch(1);
        List<Boolean> estimated = new CopyOnWriteArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < riders; i++) {
                GeoPoint from = new GeoPoint(12.9 + i * 0.001, 77.6);   // the same trip would be asked once only: RouteCacheTest
                pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return estimated.add(routes.between(from, AIRPORT).estimated());
                });
            }
            ready.await();
            go.countDown();
        }
        assertThat(estimated).hasSize(riders).doesNotContain(false);
        assertThat(osrm.requests.size()).isLessThanOrEqualTo(8);
        assertThat(count("busy") + count("circuit_open")).isGreaterThanOrEqualTo(riders - 16);
    }

    @Test
    void theEstimateIsCloseToTheRealRoad() {
        Route estimate = StraightLine.estimate(MG_ROAD, AIRPORT);
        assertThat(estimate.distanceMeters()).as("34.4 km by road").isBetween(31_000L, 38_000L);
        assertThat(estimate.durationSeconds()).as("37 min by road").isBetween(1_900L, 2_700L);
        assertThat(StraightLine.estimate(MG_ROAD, MG_ROAD)).isEqualTo(new Route(0, 0, true));
        assertThat(StraightLine.meters(new GeoPoint(0, 0), new GeoPoint(0, 180))).as("half the globe, no NaN")
                .isBetween(20_015_000.0, 20_016_000.0);
    }

    // --- driving times of several cars to one place ---

    private static final List<GeoPoint> CARS = List.of(new GeoPoint(12.95, 77.60), new GeoPoint(12.99, 77.61), new GeoPoint(12.98, 77.58));

    @Test
    void severalCarsAreAskedInOneCall() {
        osrm.answer = http(200, "{\"code\":\"Ok\",\"durations\":[[301.6],[null],[95]],\"sources\":[],\"destinations\":[]}");
        assertThat(routes(64).durationsTo(MG_ROAD, CARS)).as("the second one cannot get there").containsExactly(302L, null, 95L);
        assertThat(osrm.requests).containsExactly("GET /table/v1/driving/77.600000,12.950000;77.610000,12.990000;77.580000,12.980000;"
                + "77.594600,12.971600?sources=0;1;2&destinations=3&annotations=duration&generate_hints=false"
                + "&radiuses=unlimited;unlimited;unlimited;1000 HTTP/1.1");
        assertThat(count("road")).isEqualTo(1);
        assertThat(routes(64).durationsTo(MG_ROAD, List.of())).isEmpty();
        assertThat(osrm.requests).as("nobody to ask about").hasSize(1);
    }

    @Test
    void withoutAUsableTableTheTimesAreEstimated() {
        List<Long> estimates = CARS.stream().map(car -> StraightLine.estimate(car, MG_ROAD).durationSeconds()).toList();
        List<String> answers = List.of(FakeOsrm.SILENT, http(500, ""), http(200, "{\"code\":\"Ok\"}"), http(400, "{\"code\":\"TooBig\"}"),
                http(200, "{\"code\":\"Ok\",\"durations\":[[1],[2]]}"), http(200, "{\"code\":\"Ok\",\"durations\":[[1],[2],[]]}"),
                http(200, "{\"code\":\"Ok\",\"durations\":[[1],[2],null]}"));
        for (String answer : answers) {
            osrm.answer = answer;
            assertThat(routes(64).durationsTo(MG_ROAD, CARS)).as(answer).isEqualTo(estimates);
        }
        assertThat(count("timeout")).isEqualTo(1);
        assertThat(count("error")).isEqualTo(answers.size() - 1);
    }

    /** Without a memory, so that every call reaches the map service. */
    private Routes routes(int maxConcurrent) {
        FakeRedis redis = new FakeRedis();
        redis.mode = FakeRedis.Mode.FORGETS;
        return new Routes(new RoutingProperties(URI.create("http://127.0.0.1:" + osrm.port()), Duration.ofMillis(200), maxConcurrent, 1000,
                new RoutingProperties.Area(77.30, 12.70, 77.90, 13.35), "BLR",
                new RoutingProperties.Cache(Duration.ofNanos(1), 100, Duration.ofMinutes(5), Duration.ofMillis(50)),
                new CircuitBreakers.Settings(50, Duration.ofSeconds(5), 10, Duration.ofSeconds(1), 3)), JsonMapper.builder().build(), redis.template(), meters);
    }

    private long count(String result) {
        return meters.get("route.lookups").tag("result", result).timer().count();
    }

    private static String http(int status, String body) {
        return "HTTP/1.1 " + status + " X\r\nContent-Type: application/json\r\nContent-Length: "
                + body.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + body;
    }

    /** A bare socket server, because an HTTP server library would not misbehave like this. */
    private static final class FakeOsrm implements AutoCloseable {
        static final String SILENT = "silent";
        static final String DRIP = "drip";

        final List<String> requests = new CopyOnWriteArrayList<>();
        volatile String answer = SILENT;
        private final ServerSocket server = new ServerSocket(0, 500, InetAddress.getLoopbackAddress());

        FakeOsrm() throws IOException {
            Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket socket = server.accept();
                        Thread.ofVirtual().start(() -> serve(socket));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        private void serve(Socket socket) {
            try (socket) {
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                OutputStream out = socket.getOutputStream();
                for (String line = in.readLine(); line != null; line = in.readLine()) {
                    if (!line.startsWith("GET ")) {
                        continue;
                    }
                    requests.add(line);
                    while (!in.readLine().isEmpty()) {
                        // the other header lines
                    }
                    if (answer.equals(SILENT)) {
                        TimeUnit.SECONDS.sleep(5);
                    } else if (answer.equals(DRIP)) {
                        for (byte b : http(200, OK).getBytes(StandardCharsets.UTF_8)) {
                            out.write(b);
                            out.flush();
                            Thread.sleep(50);
                        }
                    } else {
                        out.write(answer.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                }
            } catch (IOException | InterruptedException | NullPointerException e) {
                // the client hung up
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }
}
