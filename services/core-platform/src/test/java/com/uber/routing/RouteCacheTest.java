package com.uber.routing;

import com.uber.routing.Routes.Lookup;
import com.uber.routing.Routes.Result;
import com.uber.support.FakeRedis;
import com.uber.support.FakeRedis.Mode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RouteCacheTest {

    private static final GeoPoint MG_ROAD = new GeoPoint(12.9716, 77.5946);
    private static final GeoPoint AIRPORT = new GeoPoint(13.1989, 77.7066);
    private static final Lookup ROAD = new Lookup(Result.ROAD, new Route(34416, 2207, false));

    private final FakeRedis redis = new FakeRedis();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicInteger asked = new AtomicInteger();

    /** A match ends: everybody wants the same trip in the same moment, and nobody has asked for it before. */
    @Test
    void aThousandPhonesAtOnceAreOneQuestionToTheMap() throws Exception {
        RouteCache cache = pod();
        List<Lookup> answers = atOnce(1_000, () -> cache.get(MG_ROAD, AIRPORT, osrm(ROAD, 100)));
        assertThat(asked).hasValue(1);
        assertThat(answers).hasSize(1_000).containsOnly(ROAD);
        assertThat(count("miss")).isEqualTo(1);
        assertThat(count("waited") + count("memory")).isEqualTo(999);
    }

    @Test
    void anAnswerIsUsedAgainAlsoByOtherPods() throws Exception {
        for (Lookup answer : List.of(ROAD, new Lookup(Result.NO_ROUTE, null))) {
            GeoPoint to = answer == ROAD ? AIRPORT : MG_ROAD;
            asked.set(0);
            RouteCache first = pod();
            assertThat(first.get(MG_ROAD, to, osrm(answer, 0))).isEqualTo(answer);
            assertThat(first.get(MG_ROAD, to, osrm(answer, 0))).isEqualTo(answer);
            awaitStored(answer == ROAD ? 1 : 2);
            assertThat(pod().get(MG_ROAD, to, osrm(answer, 0))).as("another pod, through Redis").isEqualTo(answer);
            assertThat(asked).hasValue(1);
        }
        assertThat(redis.values).containsEntry("route:129716,775946;131989,777066", "34416 2207")
                .containsEntry("route:129716,775946;129716,775946", "none");
    }

    @Test
    void anEstimateIsNeverKept() {
        RouteCache cache = pod();
        Lookup estimate = new Lookup(Result.TIMEOUT, null);
        assertThat(cache.get(MG_ROAD, AIRPORT, osrm(estimate, 0))).isEqualTo(estimate);
        assertThat(cache.get(MG_ROAD, AIRPORT, osrm(ROAD, 0))).as("the map is back").isEqualTo(ROAD);
        assertThat(redis.values.values()).allMatch(v -> v.equals("34416 2207"));
    }

    @Test
    void withoutRedisTheMapAnswers() {
        for (Mode mode : List.of(Mode.DOWN, Mode.SLOW)) {
            redis.mode = mode;
            long started = System.nanoTime();
            assertThat(pod().get(MG_ROAD, AIRPORT, osrm(ROAD, 0))).as(mode.name()).isEqualTo(ROAD);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).as(mode.name()).isLessThan(Duration.ofMillis(300));   // Redis' own limit is 500
        }
        assertThat(asked).hasValue(2);
    }

    @Test
    void nonsenseInRedisIsIgnored() {
        for (String value : List.of("", "34416", "34416 2207 1", "-1 5", "99999999999999999999 1", "null", "{}")) {
            FakeRedis redis = new FakeRedis();
            redis.values.put("route:129716,775946;131989,777066", value);
            assertThat(pod(redis).get(MG_ROAD, AIRPORT, osrm(ROAD, 0))).as(value).isEqualTo(ROAD);
        }
        assertThat(asked).hasValue(7);
    }

    /** Written in the same second, gone in different ones. */
    @Test
    void entriesDoNotExpireTogether() throws Exception {
        RouteCache cache = pod();
        for (int i = 0; i < 200; i++) {
            cache.get(new GeoPoint(12.8 + i * 0.001, 77.6), AIRPORT, osrm(ROAD, 0));
        }
        awaitStored(200);
        List<Long> seconds = redis.expiries.values().stream().map(Duration::toSeconds).toList();
        assertThat(seconds).allMatch(s -> s >= 254 && s <= 300);
        assertThat(seconds.stream().distinct().count()).isGreaterThan(20);
    }

    @Test
    void aBugReachesEverybodyWhoWaitsAndIsForgotten() throws Exception {
        RouteCache cache = pod();
        List<String> errors = new CopyOnWriteArrayList<>();
        atOnce(20, () -> {
            try {
                return cache.get(MG_ROAD, AIRPORT, () -> {
                    osrm(ROAD, 50).get();
                    throw new IllegalStateException("bug");
                });
            } catch (IllegalStateException e) {
                errors.add(e.getMessage());
                return ROAD;
            }
        });
        assertThat(errors).hasSize(20).containsOnly("bug");
        assertThat(cache.get(MG_ROAD, AIRPORT, osrm(ROAD, 0))).isEqualTo(ROAD);
        assertThatThrownBy(() -> cache.get(AIRPORT, MG_ROAD, () -> {
            throw new IllegalStateException("bug");
        })).hasMessage("bug");
    }

    @Test
    void neighboursShareARouteButNotTheWholeStreet() {
        GeoPoint door = new GeoPoint(12.97163, 77.59464);
        assertThat(door.rounded()).isEqualTo(MG_ROAD).isEqualTo(new GeoPoint(12.97157, 77.59456).rounded());
        assertThat(StraightLine.meters(new GeoPoint(12.97165, 77.59465), MG_ROAD)).as("moved at most").isLessThan(8);
        assertThat(new GeoPoint(12.9718, 77.5946).rounded()).as("22 m away").isNotEqualTo(MG_ROAD);
    }

    /** Each has its own memory; Redis is the same. */
    private RouteCache pod() {
        return pod(redis);
    }

    private RouteCache pod(FakeRedis redis) {
        return new RouteCache(new RoutingProperties.Cache(Duration.ofSeconds(5), 1_000, Duration.ofMinutes(5), Duration.ofMillis(50)),
                redis.template(), meters);
    }

    private Supplier<Lookup> osrm(Lookup answer, long millis) {
        return () -> {
            asked.incrementAndGet();
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return answer;
        };
    }

    private long count(String result) {
        return (long) meters.get("route.cache").tag("result", result).counter().count();
    }

    private void awaitStored(int entries) throws InterruptedException {
        for (int i = 0; i < 200 && redis.expiries.size() < entries; i++) {
            Thread.sleep(10);
        }
        assertThat(redis.expiries).hasSizeGreaterThanOrEqualTo(entries);
    }

    static <T> List<T> atOnce(int callers, Supplier<T> call) throws InterruptedException {
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch go = new CountDownLatch(1);
        List<T> results = new CopyOnWriteArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < callers; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return results.add(call.get());
                });
            }
            ready.await();
            go.countDown();
        }
        return results;
    }
}
