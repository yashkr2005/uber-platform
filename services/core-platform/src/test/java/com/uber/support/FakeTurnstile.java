package com.uber.support;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Stands in for Cloudflare's siteverify API, so tests never depend on the
 * internet. Token "pass" verifies, "slow" answers after 3 s (longer than the
 * app's timeout), anything else fails. A wrong secret always fails.
 */
public final class FakeTurnstile {

    public static final String SECRET = "it-turnstile-secret";

    private final HttpServer server;
    private final AtomicReference<String> lastRemoteIp = new AtomicReference<>();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger warmUps = new AtomicInteger();

    private FakeTurnstile(HttpServer server) {
        this.server = server;
    }

    public static FakeTurnstile start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            FakeTurnstile fake = new FakeTurnstile(server);
            server.createContext("/siteverify", exchange -> {
                Map<String, String> form = parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String token = form.getOrDefault("response", "");
                fake.calls.incrementAndGet();
                fake.lastRemoteIp.set(form.get("remoteip"));
                if ("warm-up".equals(token) && fake.warmUps.incrementAndGet() == 1) {
                    sleep(3_000);   // like the first call of a new JVM: too slow, the app must ask again
                }
                if ("slow".equals(token)) {
                    sleep(3_000);
                }
                boolean success = SECRET.equals(form.get("secret")) && ("pass".equals(token) || "slow".equals(token));
                byte[] body = ("{\"success\":" + success + "}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
            server.start();
            return fake;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public String verifyUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/siteverify";
    }

    public String lastRemoteIp() {
        return lastRemoteIp.get();
    }

    public int warmUps() {
        return warmUps.get();
    }

    public int calls() {
        return calls.get();
    }

    private static Map<String, String> parse(String form) {
        Map<String, String> values = new HashMap<>();
        for (String pair : form.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2) {
                values.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
            }
        }
        return values;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
