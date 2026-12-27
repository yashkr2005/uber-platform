package com.uber.common.web;

import com.uber.common.resilience.Rush;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** A limit that does not work would let these tests wait for ever, so each has a thread of its own that can be left behind. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RequestLimitTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicLong clock = new AtomicLong();
    private final Rush rush = new Rush(Duration.ofSeconds(1), clock::get);
    private final RequestLimit limit = new RequestLimit(new RequestLimit.Limits(Duration.ofMillis(200), Duration.ofMillis(100),
            new RequestLimit.Limits.Range(4, 8, 16), new RequestLimit.Limits.Range(2, 2, 2)), rush, meters, JsonMapper.shared());

    private MockHttpServletResponse send(String path, FilterChain work) throws Exception {
        return send("GET", path, work);
    }

    private MockHttpServletResponse send(String method, String path, FilterChain work) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        limit.doFilter(new MockHttpServletRequest(method, path), response, work);
        return response;
    }

    private double gauge(String name, String kind) {
        return meters.get(name).tag("kind", kind).gauge().value();
    }

    @Test
    void whatDoesNotFitIsRefusedSoonAndEverythingElseIsFinished() throws Exception {
        CountDownLatch finish = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<MockHttpServletResponse>> inWork = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                inWork.add(threads.submit(() -> send("/api/v1/me/trip", (request, response) -> await(finish))));
            }
            while (gauge("requests.taken", "rides") < 8) {
                Thread.sleep(5);
            }
            MockHttpServletResponse refused = send("/api/v1/me/trip", (request, response) -> {
                throw new AssertionError("must not be begun");
            });
            assertThat(refused.getStatus()).isEqualTo(503);
            assertThat(refused.getHeader("Retry-After")).isEqualTo("1");
            assertThat(refused.getContentAsString()).contains("\"code\":\"OVERLOADED\"");
            assertThat(meters.get("requests.refused").tag("kind", "rides").counter().count()).isEqualTo(1);

            // Whoever wants to log in has other places, and the gateway always gets the public keys.
            assertThat(send("/api/v1/auth/login", (request, response) -> { }).getStatus()).isEqualTo(200);
            assertThat(send("/.well-known/jwks.json", (request, response) -> { }).getStatus()).isEqualTo(200);

            finish.countDown();
            for (var answer : inWork) {
                assertThat(answer.get().getStatus()).isEqualTo(200);
            }
        }
        assertThat(gauge("requests.taken", "rides")).isZero();
    }

    /** Forty people tap in the same moment, and the pod works quickly: nobody is refused. */
    @Test
    void aBurstWaitsForAMomentInsteadOfBeingRefused() throws Exception {
        CountDownLatch together = new CountDownLatch(40);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<MockHttpServletResponse>> taps = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                taps.add(threads.submit(() -> {
                    together.countDown();
                    await(together);
                    return send("/api/v1/me/trip", (request, response) -> sleep(5));
                }));
            }
            for (var tap : taps) {
                assertThat(tap.get().getStatus()).isEqualTo(200);
            }
        }
        assertThat(meters.get("requests.refused").tag("kind", "rides").counter().count()).isZero();
        assertThat(gauge("requests.taken", "rides")).isZero();
    }

    /** Everybody wants a ride at once. They get half of the eight places; who is on a ride gets the others. */
    @Test
    void whoeverIsOnARideComesBeforeWhoeverWantsToBeginOne() throws Exception {
        CountDownLatch finish = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<MockHttpServletResponse>> rush = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                String path = i % 2 == 0 ? "/api/v1/quotes" : "/api/v1/trips";
                rush.add(threads.submit(() -> send("POST", path, (request, response) -> await(finish))));
            }
            while (meters.get("requests.refused").tag("kind", "new_rides").counter().count() < 36) {
                Thread.sleep(5);
            }
            assertThat(gauge("requests.taken", "rides")).isEqualTo(4);
            assertThat(send("POST", "/api/v1/trips", (request, response) -> { }).getHeader("Retry-After")).as("they come back later than the others").matches("[3-9]|10");
            assertThat(send("POST", "/api/v1/trips/0197a000-0000-7000-8000-000000000001/complete", (request, response) -> { }).getStatus()).isEqualTo(200);
            assertThat(send("GET", "/api/v1/trips", (request, response) -> { }).getStatus()).isEqualTo(200);
            finish.countDown();
            for (var answer : rush) {
                assertThat(answer.get().getStatus()).isIn(200, 503);
            }
        }
        assertThat(meters.get("requests.refused").tag("kind", "rides").counter().count()).isZero();
        assertThat(gauge("requests.taken", "rides")).isZero();

        // All places were given back: half of them fit again. (There are fewer now, because those answers were late.)
        int half = (int) gauge("requests.limit", "rides") / 2;
        assertThat(half).isPositive();
        CountDownLatch together = new CountDownLatch(half);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < half; i++) {
                threads.submit(() -> send("POST", "/api/v1/quotes", (request, response) -> {
                    together.countDown();
                    await(together);
                }));
            }
        }
        assertThat(together.getCount()).isZero();
    }

    /** Somebody on a ride found no place. For a second only one in eight may be somebody new, and nobody new waits for a place. */
    @Test
    void whenRidesHaveToWaitHardlyAnyNewOneBegins() throws Exception {
        CountDownLatch full = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 8; i++) {
                threads.submit(() -> send("GET", "/api/v1/me/trip", (request, response) -> await(full)));
            }
            until("rides", 8);
            assertThat(rush.isOn()).isFalse();
            assertThat(send("GET", "/api/v1/me/trip", (request, response) -> { }).getStatus()).isEqualTo(503);
            assertThat(rush.isOn()).isTrue();
            full.countDown();
            until("rides", 0);

            threads.submit(() -> send("POST", "/api/v1/trips", (request, response) -> await(finish)));
            until("rides", 1);
            assertThat(send("POST", "/api/v1/quotes", (request, response) -> { }).getStatus()).as("a second one").isEqualTo(503);
            assertThat(send("GET", "/api/v1/me/trip", (request, response) -> { }).getStatus()).as("on a ride").isEqualTo(200);

            clock.addAndGet(Duration.ofMillis(1001).toNanos());
            assertThat(send("POST", "/api/v1/quotes", (request, response) -> { }).getStatus()).as("a second later").isEqualTo(200);
            finish.countDown();
        }
    }

    private void until(String kind, int taken) throws InterruptedException {
        while (gauge("requests.taken", kind) != taken) {
            Thread.sleep(5);
        }
    }

    @Test
    void aFloodOfLoginsDoesNotTakeThePlacesOfTheRides() throws Exception {
        CountDownLatch finish = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<MockHttpServletResponse>> flood = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                flood.add(threads.submit(() -> send("/api/v1/auth/login", (request, response) -> await(finish))));
            }
            while (meters.get("requests.refused").tag("kind", "logins").counter().count() < 48) {
                Thread.sleep(5);
            }
            assertThat(send("/api/v1/me/trip", (request, response) -> { }).getStatus()).isEqualTo(200);
            assertThat(rush.isOn()).as("logins that wait hold no ride back").isFalse();
            finish.countDown();
        }
    }

    @Test
    void lateAnswersMakeItSmallerAndAnswersInTimeLargerAgain() throws Exception {
        for (int i = 0; i < 20; i++) {
            send("/api/v1/me/trip", (request, response) -> sleep(210));
        }
        assertThat(gauge("requests.limit", "rides")).as("never below the least").isEqualTo(4);

        for (int i = 0; i < 20; i++) {
            send("/api/v1/me/trip", (request, response) -> { });
        }
        assertThat(gauge("requests.limit", "rides")).as("one at a time says nothing about more").isEqualTo(4);

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < 20; round++) {
                CountDownLatch together = new CountDownLatch((int) gauge("requests.limit", "rides"));
                int many = (int) together.getCount();
                List<Future<MockHttpServletResponse>> answers = new ArrayList<>();
                for (int i = 0; i < many; i++) {
                    answers.add(threads.submit(() -> send("/api/v1/me/trip", (request, response) -> {
                        together.countDown();
                        await(together);
                    })));
                }
                for (var answer : answers) {
                    answer.get();
                }
            }
        }
        assertThat(gauge("requests.limit", "rides")).as("never above the most").isEqualTo(16);

        CountDownLatch half = new CountDownLatch(8);   // and half of it for new rides, not half of what it was at the start
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 8; i++) {
                threads.submit(() -> send("POST", "/api/v1/quotes", (request, response) -> {
                    half.countDown();
                    await(half);
                }));
            }
        }
        assertThat(half.getCount()).isZero();
    }

    @Test
    void aRequestThatFailsGivesItsPlaceBack() {
        for (int i = 0; i < 50; i++) {
            try {
                send("/api/v1/me/trip", (request, response) -> {
                    throw new IllegalStateException("bug");
                });
            } catch (Exception expected) {
                // as it should
            }
        }
        assertThat(gauge("requests.taken", "rides")).isZero();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleep(int millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
