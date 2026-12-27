package com.uber.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * A payment provider over HTTP, in the way most of them work: an order is a POST with an
 * ID of ours, the result comes later as a signed webhook, and can also be asked for.
 *
 * <p>Whatever is not a clear answer is {@link PaymentProvider.Unavailable}, also a 401 or
 * a 400. Those are our mistakes (a wrong key, a changed API), and counting them as
 * "declined" would tell every rider that their card does not work.
 */
class HttpPaymentProvider implements PaymentProvider {

    private static final int MAX_ANSWER_BYTES = 1024 * 1024;
    private static final int PAGE = 500;

    private final URI base;
    private final String apiKey;
    private final Duration timeout;
    private final JsonMapper json;
    private final HttpClient http;

    HttpPaymentProvider(PaymentProperties.Provider config, JsonMapper json) {
        this.base = config.url();
        this.apiKey = config.apiKey();
        this.timeout = config.timeout();
        this.json = json;
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)   // the key must not follow one to another server
                .connectTimeout(timeout)
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();
    }

    /** As the provider writes it. */
    record OrderJson(UUID id, String kind, String reference, String status, Long amount, String currency,
                     @JsonProperty("failure_code") String failureCode, @JsonProperty("created_ms") Long createdMs) {

        /** Empty when something is missing or strange. */
        Optional<OrderState> state() {
            Status known = switch (status == null ? "" : status) {
                case "processing" -> Status.PROCESSING;
                case "succeeded" -> Status.SUCCEEDED;
                case "failed" -> Status.FAILED;
                default -> null;
            };
            if (known == null || id == null || kind == null || amount == null || currency == null || createdMs == null
                    || reference == null || reference.isBlank() || reference.length() > 64) {
                return Optional.empty();
            }
            String why = known != Status.FAILED ? null : failureCode == null || !failureCode.matches("[a-z0-9_]{1,64}") ? "unknown" : failureCode;
            return Optional.of(new OrderState(id, kind, reference, known, amount, currency, why, Instant.ofEpochMilli(createdMs)));
        }
    }

    private record PageJson(List<OrderJson> orders, String next) {
    }

    @Override
    public OrderState submit(Request request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", request.orderId());
        body.put("kind", request.kind());
        body.put("amount", request.amount());
        body.put("currency", request.currency());
        if (request.chargeId() != null) {
            body.put("charge_id", request.chargeId());
        }
        HttpResponse<byte[]> response = send("/v1/orders", HttpRequest.newBuilder()
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))));
        return state(response, request.orderId());
    }

    @Override
    public Optional<OrderState> look(UUID orderId) {
        HttpResponse<byte[]> response = send("/v1/orders/" + orderId, HttpRequest.newBuilder().GET());
        return response.statusCode() == 404 ? Optional.empty() : Optional.of(state(response, orderId));
    }

    @Override
    public void statement(Instant from, Instant to, Consumer<List<OrderState>> page) {
        String after = "";
        do {
            HttpResponse<byte[]> response = send("/v1/orders?from_ms=" + from.toEpochMilli() + "&to_ms=" + to.toEpochMilli()
                    + "&limit=" + PAGE + "&after=" + after, HttpRequest.newBuilder().GET());
            PageJson answer = parse(response, PageJson.class);
            if (answer.orders() == null) {
                throw new Unavailable("a statement without orders");
            }
            page.accept(answer.orders().stream()
                    .map(order -> order.state().orElseThrow(() -> new Unavailable("an order in the statement is incomplete"))).toList());
            after = answer.next();
        } while (after != null && !after.isEmpty());
    }

    private OrderState state(HttpResponse<byte[]> response, UUID expected) {
        OrderState state = parse(response, OrderJson.class).state().orElseThrow(() -> new Unavailable("an incomplete answer"));
        if (!state.orderId().equals(expected)) {
            throw new Unavailable("an answer about another order");
        }
        return state;
    }

    private <T> T parse(HttpResponse<byte[]> response, Class<T> type) {
        if (response.statusCode() / 100 != 2) {
            throw new Unavailable("HTTP " + response.statusCode());
        }
        try {
            T answer = json.readValue(response.body(), type);
            if (answer != null) {
                return answer;
            }
        } catch (JacksonException e) {
            // below; the message of the exception would repeat the content
        }
        throw new Unavailable("HTTP " + response.statusCode() + " without a usable answer");
    }

    /** One limit for the whole call: connecting, waiting and reading. */
    private HttpResponse<byte[]> send(String path, HttpRequest.Builder request) {
        CompletableFuture<HttpResponse<byte[]>> call = http.sendAsync(
                request.uri(base.resolve(path)).header("Authorization", "Bearer " + apiKey).build(),
                BodyHandlers.limiting(BodyHandlers.ofByteArray(), MAX_ANSWER_BYTES));
        try {
            return call.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            throw new Unavailable("no answer within " + timeout.toMillis() + " ms");
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new Unavailable("interrupted");
        } catch (ExecutionException e) {
            throw new Unavailable(e.getCause().getClass().getSimpleName());
        }
    }
}
