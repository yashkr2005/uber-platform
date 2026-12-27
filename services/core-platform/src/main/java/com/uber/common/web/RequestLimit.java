package com.uber.common.web;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntUnaryOperator;

/**
 * Refuses early what this pod cannot answer in time.
 *
 * <p>Envoy waits 2.5 s for an answer, then gives up. The service does not notice and goes on
 * working. So a pod that was too slow for a moment (just started, or the database paused) worked only
 * on requests nobody waited for any more, while the phones sent them again. In a load test they
 * filled the memory within a minute, Java ended, started cold, and it all began again.
 *
 * <p>How many requests a pod can take depends on what is slow right now, so no fixed number is
 * right. The limit finds it by itself, the way TCP finds the speed of a line: every answer in
 * time allows one more, every late one takes a tenth away. A pod that has just started begins with
 * few, because Java is slow until it has compiled the code.
 *
 * <p>Forty taps in the same moment are no overload: whoever finds no place waits a quarter of a
 * second for one before they are refused. That is enough for a pod that works quickly, and
 * one that does not gets no more to do.
 *
 * <p>Two limits, as in Envoy's circuit breaker: a flood of logins must not take the places of
 * people who are on a ride.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 3)   // after CorrelationIdFilter: a refusal is logged and has its request ID
public class RequestLimit extends OncePerRequestFilter {

    /**
     * @param late   an answer after this long is of no use any more: a little less than Envoy's patience
     * @param patience so long a request waits for a place. Together with late less than Envoy's patience
     * @param rides  everything a logged-in person does
     * @param logins what comes without a token: logins, and messages of the payment provider
     */
    @ConfigurationProperties("uber.requests")
    public record Limits(Duration late, Duration patience, Range rides, Range logins) {
        /** @param most as many as Envoy lets through to one pod (circuit breaker in infra/envoy/envoy.yaml) */
        public record Range(int least, int start, int most) {
        }
    }

    private final long lateNanos;
    private final Places rides;
    private final Places logins;
    private final JsonMapper json;

    public RequestLimit(Limits limits, MeterRegistry meters, JsonMapper json) {
        this.lateNanos = limits.late().toNanos();
        this.rides = new Places("rides", limits.rides(), limits.patience(), meters);
        this.logins = new Places("logins", limits.logins(), limits.patience(), meters);
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/");   // the gateway always gets the public keys
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        Places places = path.startsWith("/api/v1/auth/") || path.startsWith("/api/v1/webhooks/") ? logins : rides;
        if (!places.enter()) {
            response.setHeader(HttpHeaders.RETRY_AFTER, ApiExceptionHandler.BUSY_RETRY_AFTER_SECONDS);
            ProblemResponses.write(response, json, HttpStatus.SERVICE_UNAVAILABLE, "OVERLOADED",
                    "Too many requests at the moment; try again shortly");
            return;
        }
        long start = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            places.leave(System.nanoTime() - start < lateNanos);
        }
    }

    static final class Places {
        private final int least;
        private final int most;
        private final Counter refused;
        private final long patienceNanos;
        private final AtomicInteger limit;
        private final Free free;

        Places(String kind, Limits.Range range, Duration patience, MeterRegistry meters) {
            this.least = range.least();
            this.most = range.most();
            this.patienceNanos = patience.toNanos();
            this.limit = new AtomicInteger(range.start());
            this.free = new Free(range.start());
            this.refused = Counter.builder("requests.refused").tag("kind", kind)
                    .description("Refused at once, because this pod has more to do than it can").register(meters);
            Gauge.builder("requests.limit", limit, AtomicInteger::get).tag("kind", kind)
                    .description("How many requests this pod takes at a time at the moment").strongReference(true).register(meters);
            Gauge.builder("requests.taken", this, Places::taken).tag("kind", kind)
                    .description("Requests being worked on").strongReference(true).register(meters);
        }

        int taken() {
            return Math.max(0, limit.get() - free.availablePermits());
        }

        boolean enter() {
            try {
                if (free.tryAcquire() || free.tryAcquire(patienceNanos, TimeUnit.NANOSECONDS)) {
                    return true;
                }
            } catch (InterruptedException e) {   // the pod is stopping
                Thread.currentThread().interrupt();
            }
            refused.increment();
            return false;
        }

        void leave(boolean inTime) {
            if (!inTime) {
                change(now -> Math.max(least, now * 9 / 10));
            } else if (taken() * 2 > limit.get()) {   // with half of the places empty, an answer in time proves nothing
                change(now -> Math.min(most, now + 1));
            }
            free.release();
        }

        private void change(IntUnaryOperator step) {
            int before = limit.getAndUpdate(step);
            int more = step.applyAsInt(before) - before;
            if (more > 0) {
                free.release(more);
            } else if (more < 0) {
                free.takeAway(-more);
            }
        }
    }

    /** Places can also be taken away while all are in use: then the next ones to become free are gone. */
    private static final class Free extends Semaphore {
        Free(int places) {
            super(places, true);   // whoever came first gets the next place
        }

        void takeAway(int places) {
            reducePermits(places);
        }
    }
}
