package com.uber.routing;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Asks OSRM, the map service, for the fastest way by car.
 *
 * <p>One time limit covers the whole call: finding the host, connecting, waiting
 * and reading. A "read timeout" would not: it starts again with every byte, so a
 * server that sends one byte now and then could hold a request for minutes.
 */
class OsrmClient {

    /** An answer has about 400 bytes; whatever is much longer is not OSRM. */
    private static final int MAX_ANSWER_BYTES = 16 * 1024;

    private final URI base;
    private final Duration timeout;
    private final int snapMeters;
    private final JsonMapper json;
    private final HttpClient http;

    OsrmClient(RoutingProperties properties, JsonMapper json) {
        this.base = properties.osrmUrl();
        this.timeout = properties.timeout();
        this.snapMeters = properties.snapMeters();
        this.json = json;
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(timeout)
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();
    }

    /** OSRM did not give a usable answer. No stack trace: in an outage this happens thousands of times. */
    static final class Unavailable extends RuntimeException {
        final boolean timedOut;

        Unavailable(String message, boolean timedOut) {
            super(message, null, false, false);
            this.timedOut = timedOut;
        }
    }

    private record Answer(String code, List<Leg> routes) {
    }

    private record Leg(Double distance, Double duration) {
    }

    /**
     * The fastest route, or empty when OSRM is sure that there is none: no road
     * within the snap distance of one of the points (NoSegment), or no way
     * between them (NoRoute). That is an answer, not a failure.
     */
    Optional<Route> route(GeoPoint from, GeoPoint to) {
        // Longitude first. Locale.ROOT: elsewhere 12.97 could be written 12,97 or with other digits.
        // Without radiuses OSRM moves any point to its nearest road, however far: from Delhi to Bengaluru.
        URI uri = base.resolve(String.format(Locale.ROOT, "/route/v1/driving/%.6f,%.6f;%.6f,%.6f"
                        + "?overview=false&steps=false&generate_hints=false&radiuses=%d;%d",
                from.lng(), from.lat(), to.lng(), to.lat(), snapMeters, snapMeters));
        CompletableFuture<HttpResponse<byte[]>> call = http.sendAsync(HttpRequest.newBuilder(uri).build(),
                BodyHandlers.limiting(BodyHandlers.ofByteArray(), MAX_ANSWER_BYTES));
        try {
            return read(call.get(timeout.toNanos(), TimeUnit.NANOSECONDS));
        } catch (TimeoutException e) {
            call.cancel(true);   // also closes the connection
            throw new Unavailable("no answer within " + timeout.toMillis() + " ms", true);
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new Unavailable("interrupted", false);
        } catch (ExecutionException e) {
            throw new Unavailable(String.valueOf(e.getCause()), false);
        }
    }

    private Optional<Route> read(HttpResponse<byte[]> response) {
        Answer answer;
        try {
            answer = json.readValue(response.body(), Answer.class);
        } catch (JacksonException e) {
            throw new Unavailable("HTTP " + response.statusCode() + " without a JSON answer", false);
        }
        String code = answer == null || answer.code() == null ? "" : answer.code();
        if (code.equals("NoRoute") || code.equals("NoSegment")) {
            return Optional.empty();
        }
        if (response.statusCode() != 200 || !code.equals("Ok") || answer.routes() == null || answer.routes().isEmpty()
                || !valid(answer.routes().getFirst())) {
            throw new Unavailable("HTTP " + response.statusCode() + ", code " + code, false);
        }
        Leg best = answer.routes().getFirst();
        return Optional.of(new Route(Math.round(best.distance()), Math.round(best.duration()), false));
    }

    private static boolean valid(Leg leg) {
        return leg != null && leg.distance() != null && leg.distance() >= 0 && leg.duration() != null && leg.duration() >= 0;
    }
}
