package com.uber.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A payment provider that moves no money: it takes orders, decides, and sends signed
 * webhooks, and it can be told to behave badly.
 *
 * <p>One file and only what the JDK has, for two uses: the integration tests start it
 * inside the test run, and the development stack runs the same file as a container
 * (payment-simulator in infra/docker-compose.yml). So what was
 * tested and what runs behave alike.
 *
 * <pre>
 *   POST /v1/orders                 {"id", "kind": "charge"|"refund", "amount", "currency", "charge_id"?}
 *   GET  /v1/orders/{id}
 *   GET  /v1/orders?from_ms=&to_ms=&after=&limit=
 *   POST /behaviour                 {"mode": "...", "delay_ms": 0, "copies": 1}   for the orders that come next
 * </pre>
 */
public final class PaymentSimulator {

    public enum Mode {
        /** Takes the order, decides after the delay, and sends the webhook. */
        PAYS,
        /** The same, with "failed". */
        DECLINES,
        /** Decides, but never sends a webhook. */
        SILENT,
        /** Takes the order, and the answer to our call never arrives. The webhook does. */
        LOSES_ANSWER,
        /** Confirms another amount than it was asked for. */
        WRONG_AMOUNT,
        /** Says "failed", and "succeeded" a moment later. */
        CHANGES_ITS_MIND,
        /** Answers HTTP 500 and has not taken the order. */
        BROKEN
    }

    public record Order(String id, String kind, String chargeId, long amount, String currency, String reference, long createdMs, String status, String failure) {
        public Order with(String status, String failure) {
            return new Order(id, kind, chargeId, amount, currency, reference, createdMs, status, failure);
        }

        String json() {
            return "{\"id\":\"%s\",\"kind\":\"%s\",\"reference\":\"%s\",\"status\":\"%s\",\"amount\":%d,\"currency\":\"%s\",\"created_ms\":%d%s}"
                    .formatted(id, kind, reference, status, amount, currency, createdMs, failure == null ? "" : ",\"failure_code\":\"" + failure + "\"");
        }
    }

    private final String apiKey;
    private final String webhookSecret;
    /** The tests learn it only when their app has started. */
    public volatile String webhookUrl;
    private final Path file;
    private final HttpServer server;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build();
    /** Messages on their way at the same time. Without a limit, a thousand payments a minute filled the memory. */
    private final Semaphore sending = new Semaphore(32);
    private final ScheduledExecutorService later = Executors.newScheduledThreadPool(1, Thread.ofPlatform().daemon().factory());
    private final Map<String, Order> orders = new ConcurrentHashMap<>();
    public final AtomicInteger calls = new AtomicInteger();
    public volatile Mode mode = Mode.PAYS;
    public volatile long delayMs = 50;
    public volatile int copies = 1;

    /** @param file remembers the orders over a restart, or null */
    public PaymentSimulator(int port, String apiKey, String webhookSecret, String webhookUrl, Path file) throws IOException {
        this.apiKey = apiKey;
        this.webhookSecret = webhookSecret;
        this.webhookUrl = webhookUrl;
        this.file = file;
        if (file != null && Files.exists(file)) {
            for (String line : Files.readAllLines(file)) {   // the last line about an order counts
                Order order = order(line, text(line, "reference"), number(line, "created_ms"), text(line, "status"), text(line, "failure_code"));
                orders.put(order.id(), order);
            }
            // Stopped before it had decided: that comes now.
            orders.values().stream().filter(order -> order.status().equals("processing")).map(Order::id).toList()
                    .forEach(id -> later.schedule(() -> decide(id, Mode.PAYS), 1, TimeUnit.SECONDS));
        }
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
    }

    /** For the tests: on any free port, and nothing is kept. */
    public static PaymentSimulator start(String apiKey, String webhookSecret) {
        try {
            return new PaymentSimulator(0, apiKey, webhookSecret, "http://127.0.0.1:1/", null);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    public static void main(String[] args) throws IOException {
        PaymentSimulator simulator = new PaymentSimulator(8095, env("PAYMENT_API_KEY"), env("PAYMENT_WEBHOOK_SECRET"), env("WEBHOOK_URL"), Path.of(env("ORDERS_FILE")));
        simulator.delayMs = 300;
        System.out.println("payment simulator on " + simulator.port() + ", " + simulator.orders.size() + " orders remembered");
    }

    private static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is not set");
        }
        return value;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public void behave(Mode mode, long delayMs, int copies) {
        this.mode = mode;
        this.delayMs = delayMs;
        this.copies = copies;
    }

    public void stop() {
        server.stop(0);
        later.shutdownNow();
    }

    public List<Order> orders() {
        return List.copyOf(orders.values());
    }

    /** An order that the app has never made, or one that has vanished: for the daily comparison. */
    public void put(Order order) {
        orders.put(order.id(), order);
    }

    public void forget(String id) {
        orders.remove(id);
    }

    // --- HTTP ---------------------------------------------------------------------------

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readNBytes(64 * 1024), StandardCharsets.UTF_8);
            if (path.equals("/health")) {
                answer(exchange, 200, "{}");
            } else if (!MessageDigest.isEqual(("Bearer " + apiKey).getBytes(StandardCharsets.UTF_8),
                    String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")).getBytes(StandardCharsets.UTF_8))) {
                answer(exchange, 401, "{\"error\":\"unauthorized\"}");
            } else if (path.equals("/behaviour")) {
                behave(Mode.valueOf(text(body, "mode")), number(body, "delay_ms"), (int) number(body, "copies"));
                answer(exchange, 200, "{}");
            } else if (path.equals("/v1/orders") && exchange.getRequestMethod().equals("POST")) {
                submit(exchange, body);
            } else if (path.equals("/v1/orders")) {
                list(exchange);
            } else {
                Order order = orders.get(path.substring(path.lastIndexOf('/') + 1));
                calls.incrementAndGet();
                answer(exchange, order == null ? 404 : 200, order == null ? "{\"error\":\"not found\"}" : order.json());
            }
        }
    }

    private void submit(HttpExchange exchange, String body) throws IOException {
        calls.incrementAndGet();
        Mode now = mode;
        if (now == Mode.BROKEN) {
            answer(exchange, 500, "{\"error\":\"broken\"}");
            return;
        }
        String id = text(body, "id");
        boolean[] isNew = {false};
        Order order = orders.computeIfAbsent(id, key -> {   // the same ID again is the same order
            isNew[0] = true;
            Order o = order(body, "sim_" + UUID.randomUUID().toString().replace("-", ""), System.currentTimeMillis(), "processing", null);
            return now != Mode.WRONG_AMOUNT ? o
                    : new Order(o.id(), o.kind(), o.chargeId(), o.amount() + 100, o.currency(), o.reference(), o.createdMs(), o.status(), null);
        });
        if (isNew[0]) {
            remember(order);
            later.schedule(() -> decide(id, now), delayMs, TimeUnit.MILLISECONDS);
        }
        if (now == Mode.LOSES_ANSWER && isNew[0]) {
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                return;
            }
        }
        answer(exchange, 200, order.json());
    }

    private void decide(String id, Mode how) {
        boolean first = how == Mode.DECLINES || how == Mode.CHANGES_ITS_MIND;
        Order decided = orders.computeIfPresent(id, (key, o) -> o.with(first ? "failed" : "succeeded", first ? "insufficient_funds" : null));
        if (decided == null) {
            return;
        }
        remember(decided);
        if (how != Mode.SILENT) {
            webhook(decided, copies);
        }
        if (how == Mode.CHANGES_ITS_MIND) {
            later.schedule(() -> decide(id, Mode.PAYS), 500, TimeUnit.MILLISECONDS);
        }
    }

    private void list(HttpExchange exchange) throws IOException {
        Map<String, String> query = new TreeMap<>();
        for (String part : exchange.getRequestURI().getQuery().split("&")) {
            String[] pair = part.split("=", 2);
            query.put(pair[0], pair[1]);
        }
        long from = Long.parseLong(query.get("from_ms"));
        long to = Long.parseLong(query.get("to_ms"));
        int limit = Integer.parseInt(query.get("limit"));
        List<Order> page = orders.values().stream().filter(o -> o.createdMs() >= from && o.createdMs() < to && o.id().compareTo(query.get("after")) > 0)
                .sorted(Comparator.comparing(Order::id)).limit(limit).toList();
        answer(exchange, 200, "{\"orders\":[" + page.stream().map(Order::json).collect(Collectors.joining(",")) + "],\"next\":\""
                + (page.size() == limit ? page.getLast().id() : "") + "\"}");
    }

    private static void answer(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    // --- Webhooks --------------------------------------------------------------------------

    /** All copies at the same moment, with the same event ID. Each is repeated until somebody says 200. */
    private void webhook(Order order, int copies) {
        String body = event("evt_" + UUID.randomUUID().toString().replace("-", ""), order);
        for (int i = 0; i < copies; i++) {
            Thread.startVirtualThread(() -> {
                try {
                    for (int attempt = 0; attempt < 8; attempt++) {
                        sending.acquire();
                        int status;
                        try {
                            status = send(body, signature(body, System.currentTimeMillis() / 1000));
                        } finally {
                            sending.release();
                        }
                        if (status == 200) {
                            return;
                        }
                        Thread.sleep(500L << attempt);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }
    }

    public static String event(String eventId, Order order) {
        return "{\"id\":\"" + eventId + "\",\"type\":\"" + order.kind() + "." + order.status() + "\",\"order\":" + order.json() + "}";
    }

    public String signature(String body, long seconds) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "t=" + seconds + ",v1=" + HexFormat.of().formatHex(mac.doFinal((seconds + "." + body).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return the status, or 0 if nobody was there */
    public int send(String body, String signature) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(webhookUrl)).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (signature != null) {
            request.header("Payment-Signature", signature);
        }
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException e) {
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        }
    }

    // --- The little JSON it needs --------------------------------------------------------------

    private static Order order(String json, String reference, long createdMs, String status, String failure) {
        return new Order(text(json, "id"), text(json, "kind"), text(json, "charge_id"), number(json, "amount"), text(json, "currency"),
                reference, createdMs, status, failure);
    }

    private static String text(String json, String name) {
        Matcher found = Pattern.compile("\"" + name + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return found.find() ? found.group(1) : null;
    }

    private static long number(String json, String name) {
        Matcher found = Pattern.compile("\"" + name + "\"\\s*:\\s*(-?[0-9]+)").matcher(json);
        return found.find() ? Long.parseLong(found.group(1)) : 0;
    }

    private synchronized void remember(Order order) {
        if (file == null) {
            return;
        }
        try {
            Files.writeString(file, order.json() + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.err.println("order not remembered: " + e.getClass().getSimpleName());
        }
    }
}
