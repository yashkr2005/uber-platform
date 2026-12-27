package com.uber.common.web;

import com.uber.common.resilience.Rush;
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
import java.util.concurrent.ThreadLocalRandom;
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
 * <p>Whoever is on a ride comes first. A ride is a dozen requests: refuse one of the later ones, and
 * the work for all before it was for nothing. In a load test with twice as much as the computer could
 * do, nearly everybody got a booking and only one in four got to the end. So prices and bookings may
 * take half of the places at most, and an eighth as soon as rides that are going on have to wait
 * ({@link Rush}): two requests begin a ride, and it needs at least four more. An eighth, not
 * none: otherwise somebody who only makes others wait could end all bookings.
 *
 * <p>Forty taps in the same moment are no overload: whoever finds no place waits a quarter of a
 * second for one before they are refused. That is enough for a pod that works quickly, and
 * one that does not gets no more to do.
 *
 * <p>Logins have a limit of their own, as in Envoy's circuit breaker: a flood of them must not take
 * the places of people who are on a ride.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 3)   // after CorrelationIdFilter: a refusal is logged and has its request ID
public class RequestLimit extends OncePerRequestFilter {

    /**
     * @param late   a pod whose answers take this long has too much to do. Much less than Envoy's patience:
     *               more requests at a time do not get more done then, all of them only wait longer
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

    /** Seconds for whoever only wants to begin: not the same for all, or they would all come back together. */
    private static final int LATER = 3;
    private static final int LATEST = 10;

    private final long lateNanos;
    private final Places rides;
    private final Places logins;
    private final JsonMapper json;

    public RequestLimit(Limits limits, Rush rush, MeterRegistry meters, JsonMapper json) {
        this.lateNanos = limits.late().toNanos();
        this.rides = new Places("rides", limits.rides(), limits.patience(), rush, meters);
        this.logins = new Places("logins", limits.logins(), limits.patience(), new Rush(), meters);   // that logins wait says nothing about rides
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
        boolean begins = "POST".equals(request.getMethod()) && (path.equals("/api/v1/quotes") || path.equals("/api/v1/trips"));
        if (!places.enter(begins)) {
            response.setHeader(HttpHeaders.RETRY_AFTER, begins ? String.valueOf(ThreadLocalRandom.current().nextInt(LATER, LATEST + 1)) : ApiExceptionHandler.BUSY_RETRY_AFTER_SECONDS);
            ProblemResponses.write(response, json, HttpStatus.SERVICE_UNAVAILABLE, "OVERLOADED",
                    "Too many requests at the moment; try again shortly");
            return;
        }
        long start = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            places.leave(begins, System.nanoTime() - start < lateNanos);
        }
    }

    static final class Places {
        private final int least;
        private final int most;
        private final Counter refused;
        private final Counter refusedToBegin;
        private final long patienceNanos;
        private final AtomicInteger limit;
        private final Free free;
        private final Free toBegin;   // half of them: whoever begins a ride needs one of these too
        private final Rush rush;

        Places(String kind, Limits.Range range, Duration patience, Rush rush, MeterRegistry meters) {
            this.least = range.least();
            this.most = range.most();
            this.patienceNanos = patience.toNanos();
            this.rush = rush;
            this.limit = new AtomicInteger(range.start());
            this.free = new Free(range.start());
            this.toBegin = new Free(range.start() / 2);
            this.refused = refused(kind, meters);
            this.refusedToBegin = refused("new_" + kind, meters);
            Gauge.builder("requests.limit", limit, AtomicInteger::get).tag("kind", kind)
                    .description("How many requests this pod takes at a time at the moment").strongReference(true).register(meters);
            Gauge.builder("requests.taken", this, Places::taken).tag("kind", kind)
                    .description("Requests being worked on").strongReference(true).register(meters);
        }

        private static Counter refused(String kind, MeterRegistry meters) {
            return Counter.builder("requests.refused").tag("kind", kind)
                    .description("Refused at once, because this pod has more to do than it can").register(meters);
        }

        int taken() {
            return Math.max(0, limit.get() - free.availablePermits());
        }

        boolean enter(boolean begins) {
            long now = System.nanoTime();
            boolean in = begins ? begin(now) : free.get(now + patienceNanos);
            if (!begins && (!in || System.nanoTime() - now > patienceNanos / 2)) {
                rush.felt();
            }
            if (!in) {
                (begins ? refusedToBegin : refused).increment();
            }
            return in;
        }

        private boolean begin(long now) {
            long until = now + patienceNanos;
            if (rush.isOn()) {
                until = now;   // waiting would only take a place in Envoy from the others
                int beginning = limit.get() / 2 - toBegin.availablePermits();
                if (beginning >= Math.max(1, limit.get() / 8)) {
                    return false;
                }
            }
            if (!toBegin.get(until)) {
                return false;
            }
            if (!free.get(until)) {
                toBegin.release();
                return false;
            }
            return true;
        }

        void leave(boolean begins, boolean inTime) {
            if (!inTime) {
                change(now -> Math.max(least, now * 9 / 10));
            } else if (taken() * 2 > limit.get()) {   // with half of the places empty, an answer in time proves nothing
                change(now -> Math.min(most, now + 1));
            }
            free.release();
            if (begins) {
                toBegin.release();
            }
        }

        private void change(IntUnaryOperator step) {
            int before = limit.getAndUpdate(step);
            int after = step.applyAsInt(before);
            free.change(after - before);
            toBegin.change(after / 2 - before / 2);
        }
    }

    /** Places can also be taken away while all are in use: then the next ones to become free are gone. */
    private static final class Free extends Semaphore {
        Free(int places) {
            super(places, true);   // whoever came first gets the next place
        }

        boolean get(long until) {
            try {
                return tryAcquire() || tryAcquire(until - System.nanoTime(), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {   // the pod is stopping
                Thread.currentThread().interrupt();
                return false;
            }
        }

        void change(int places) {
            if (places > 0) {
                release(places);
            } else {
                reducePermits(-places);
            }
        }
    }
}
