package com.uber.support;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/** The stack's mail server for development. Tests look into its inbox, and make it refuse mails. */
public final class Mailpit extends GenericContainer<Mailpit> {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newHttpClient();

    /** @param text without the empty lines around it */
    public record Mail(String to, String subject, String text) {
    }

    Mailpit() {
        super(StackImages.of("axllent/mailpit"));
        withExposedPorts(1025, 8025);
        withEnv("MP_ENABLE_CHAOS", "true");
        waitingFor(Wait.forHttp("/readyz").forPort(8025));
    }

    int smtpPort() {
        return getMappedPort(1025);
    }

    public int mailsTo(String address) {
        return search(address).path("messages_count").asInt();
    }

    /** The newest one; waits for it. */
    public Mail mailTo(String address) {
        AtomicReference<JsonNode> found = new AtomicReference<>();
        Road.await("a mail to " + address, () -> {
            JsonNode messages = search(address).path("messages");
            found.set(messages.isEmpty() ? null : messages.get(0));
            return found.get() != null;
        });
        String text = JSON.readTree(call("GET", "/api/v1/message/" + found.get().path("ID").asString(), "")).path("Text").asString();
        return new Mail(address, found.get().path("Subject").asString(), text.strip());
    }

    public String codeFor(String address) {
        return mailTo(address).text().substring(0, 6);
    }

    /** So many percent of all mails are refused, as by a server that is overloaded. */
    public void refuse(int percent) {
        call("PUT", "/api/v1/chaos", "{\"Recipient\":{\"ErrorCode\":451,\"Probability\":" + percent + "}}");
    }

    private JsonNode search(String address) {
        return JSON.readTree(call("GET", "/api/v1/search?query=" + URLEncoder.encode("to:\"" + address + "\"", StandardCharsets.UTF_8), ""));
    }

    private String call(String method, String path, String body) {
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create("http://" + getHost() + ":" + getMappedPort(8025) + path))
                    .method(method, HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new AssertionError(path + ": " + response.statusCode() + " " + response.body());
            }
            return response.body();
        } catch (Exception e) {
            throw new AssertionError(path, e);
        }
    }
}
