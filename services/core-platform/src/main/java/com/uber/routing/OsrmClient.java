package com.uber.routing;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Asks OSRM, the map service, for the fastest way by car.
 *
 * <p>One time limit covers the whole call: finding the host, connecting, waiting
 * and reading. A "read timeout" would not: it starts again with every byte, so a
 * server that sends one byte now and then could hold a request for minutes.
 */
class OsrmClient {

    /** A route has about 400 bytes, a table for ten drivers 2,000; whatever is much longer is not OSRM. */
    private static final int MAX_ANSWER_BYTES = 16 * 1024;
    /** With every bend of the way: some 6 bytes for each, and a way through the whole city has a few thousand. */
    private static final int MAX_LINE_BYTES = 256 * 1024;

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

    private record Lines(String code, List<Line> routes) {
    }

    private record Line(String geometry) {
    }

    private record Table(String code, List<List<Double>> durations) {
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
        HttpResponse<byte[]> response = get(uri);
        Answer answer = parse(response, Answer.class);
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

    /**
     * The driving time from each of several places to one, in seconds, asked in one
     * call. null: there is no way from there. The places may be any distance from a
     * road (a driver in a large car park), the destination as in {@link #route}.
     */
    List<Long> durations(List<GeoPoint> from, GeoPoint to) {
        String places = Stream.concat(from.stream(), Stream.of(to))
                .map(p -> String.format(Locale.ROOT, "%.6f,%.6f", p.lng(), p.lat())).collect(Collectors.joining(";"));
        String sources = IntStream.range(0, from.size()).mapToObj(Integer::toString).collect(Collectors.joining(";"));
        URI uri = base.resolve("/table/v1/driving/" + places + "?sources=" + sources + "&destinations=" + from.size()
                + "&annotations=duration&generate_hints=false&radiuses=" + "unlimited;".repeat(from.size()) + snapMeters);
        HttpResponse<byte[]> response = get(uri);
        Table table = parse(response, Table.class);
        String code = table == null || table.code() == null ? "" : table.code();
        if (response.statusCode() != 200 || !code.equals("Ok") || table.durations() == null || table.durations().size() != from.size()
                || table.durations().stream().anyMatch(row -> row == null || row.size() != 1)) {
            throw new Unavailable("HTTP " + response.statusCode() + ", code " + code, false);
        }
        List<Long> seconds = new ArrayList<>();   // not List.of: it takes no null
        table.durations().forEach(row -> seconds.add(row.getFirst() == null ? null : Math.round(row.getFirst())));
        return seconds;
    }

    /**
     * The fastest way as a line on the map: every bend, from the road nearest to {@code from}.
     * Like {@link #durations}, from a car that may be any distance from a road.
     */
    Optional<List<GeoPoint>> line(GeoPoint from, GeoPoint to) {
        URI uri = base.resolve(String.format(Locale.ROOT, "/route/v1/driving/%.6f,%.6f;%.6f,%.6f"
                        + "?overview=full&geometries=polyline6&steps=false&generate_hints=false&radiuses=unlimited;%d",
                from.lng(), from.lat(), to.lng(), to.lat(), snapMeters));
        HttpResponse<byte[]> response = get(uri, MAX_LINE_BYTES);
        Lines answer = parse(response, Lines.class);
        String code = answer == null || answer.code() == null ? "" : answer.code();
        if (code.equals("NoRoute") || code.equals("NoSegment")) {
            return Optional.empty();
        }
        List<GeoPoint> points = response.statusCode() != 200 || !code.equals("Ok") || answer.routes() == null || answer.routes().isEmpty()
                || answer.routes().getFirst() == null || answer.routes().getFirst().geometry() == null
                ? List.of() : points(answer.routes().getFirst().geometry());
        if (points.isEmpty()) {
            throw new Unavailable("HTTP " + response.statusCode() + ", code " + code, false);
        }
        return Optional.of(points);
    }

    /**
     * Google's polyline format with 6 decimals: each number is the difference to the one before,
     * in pieces of 5 bits, the lowest first, each written as one character.
     *
     * @return empty for nonsense
     */
    static List<GeoPoint> points(String polyline) {
        List<GeoPoint> points = new ArrayList<>();
        long[] sum = new long[2];   // latitude, longitude
        int i = 0;
        while (i < polyline.length()) {
            for (int axis = 0; axis < 2; axis++) {
                long bits = 0;
                int shift = 0;
                int piece;
                do {
                    if (i == polyline.length() || shift > 30) {
                        return List.of();
                    }
                    piece = polyline.charAt(i++) - 63;
                    if (piece < 0 || piece > 63) {
                        return List.of();
                    }
                    bits |= (long) (piece & 31) << shift;
                    shift += 5;
                } while (piece >= 32);
                sum[axis] += (bits & 1) == 0 ? bits >> 1 : ~(bits >> 1);
            }
            if (Math.abs(sum[0]) > 90_000_000 || Math.abs(sum[1]) > 180_000_000) {
                return List.of();
            }
            points.add(new GeoPoint(sum[0] / 1e6, sum[1] / 1e6));
        }
        return points;
    }

    private HttpResponse<byte[]> get(URI uri) {
        return get(uri, MAX_ANSWER_BYTES);
    }

    private HttpResponse<byte[]> get(URI uri, int maxBytes) {
        CompletableFuture<HttpResponse<byte[]>> call = http.sendAsync(HttpRequest.newBuilder(uri).build(),
                BodyHandlers.limiting(BodyHandlers.ofByteArray(), maxBytes));
        try {
            return call.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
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

    private <T> T parse(HttpResponse<byte[]> response, Class<T> type) {
        try {
            return json.readValue(response.body(), type);
        } catch (JacksonException e) {
            throw new Unavailable("HTTP " + response.statusCode() + " without a JSON answer", false);
        }
    }

    private static boolean valid(Leg leg) {
        return leg != null && leg.distance() != null && leg.distance() >= 0 && leg.duration() != null && leg.duration() >= 0;
    }
}
