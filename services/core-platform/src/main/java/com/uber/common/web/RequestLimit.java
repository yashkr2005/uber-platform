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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Refuses at once what this pod cannot answer in time.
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
 * <p>Two limits, as in Envoy's circuit breaker: a flood of logins must not take the places of
 * people who are on a ride.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 3)   // after CorrelationIdFilter: a refusal is logged and has its request ID
public class RequestLimit extends OncePerRequestFilter {

    /**
     * @param late   an answer after this long is of no use any more: a little less than Envoy's patience
     * @param rides  everything a logged-in person does
     * @param logins what comes without a token: logins, and messages of the payment provider
     */
    @ConfigurationProperties("uber.requests")
    public record Limits(Duration late, Range rides, Range logins) {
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
        this.rides = new Places("rides", limits.rides(), meters);
        this.logins = new Places("logins", limits.logins(), meters);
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
        private final AtomicInteger limit;
        private final AtomicInteger taken = new AtomicInteger();

        Places(String kind, Limits.Range range, MeterRegistry meters) {
            this.least = range.least();
            this.most = range.most();
            this.limit = new AtomicInteger(range.start());
            this.refused = Counter.builder("requests.refused").tag("kind", kind)
                    .description("Refused at once, because this pod has more to do than it can").register(meters);
            Gauge.builder("requests.limit", limit, AtomicInteger::get).tag("kind", kind)
                    .description("How many requests this pod takes at a time at the moment").strongReference(true).register(meters);
            Gauge.builder("requests.taken", taken, AtomicInteger::get).tag("kind", kind)
                    .description("Requests being worked on").strongReference(true).register(meters);
        }

        // No lock: in a rush, hundreds of requests are here at the same moment.
        boolean enter() {
            if (taken.incrementAndGet() > limit.get()) {
                taken.decrementAndGet();
                refused.increment();
                return false;
            }
            return true;
        }

        void leave(boolean inTime) {
            int busy = taken.getAndDecrement();
            if (!inTime) {
                limit.updateAndGet(now -> Math.max(least, now * 9 / 10));
            } else if (busy * 2 > limit.get()) {   // with half of the places empty, an answer in time proves nothing
                limit.updateAndGet(now -> Math.min(most, now + 1));
            }
        }
    }
}
