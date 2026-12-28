package com.uber.support;

import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/** What the apps do, over real HTTP: requests, and the whole sign-up of a rider or driver. */
public final class TestApi {

    public static final String PASSWORD = "correct horse battery staple";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newHttpClient();
    private final String base;
    private final StringRedisTemplate redis;
    private String captchaToken = "pass";

    /** Like somebody who has not solved one. */
    public TestApi withoutCaptcha() {
        TestApi api = new TestApi(URI.create(base).getPort(), redis);
        api.captchaToken = "forged";
        return api;
    }

    public TestApi(int port, StringRedisTemplate redis) {
        this.base = "http://localhost:" + port;
        this.redis = redis;
    }

    public record Answer(int status, JsonNode body, String text) {
        public String code() {
            return body.path("code").asString("");
        }
    }

    /** A logged-in account. */
    public record Account(UUID id, String phone, String token) {
    }

    public Answer get(String path, String token) {
        return send(path, token, HttpRequest.newBuilder().GET());
    }

    public Answer delete(String path, String token) {
        return send(path, token, HttpRequest.newBuilder().DELETE());
    }

    public Answer post(String path, String token, Map<String, ?> body) {
        return send(path, token, HttpRequest.newBuilder().POST(json(body)));
    }

    public Answer post(String path, String token, Map<String, ?> body, Map<String, String> headers) {
        HttpRequest.Builder request = HttpRequest.newBuilder().POST(json(body));
        headers.forEach(request::header);
        return send(path, token, request);
    }

    public Answer put(String path, String token, Map<String, ?> body) {
        return send(path, token, HttpRequest.newBuilder().PUT(json(body)));
    }

    public Account rider() {
        String phone = newPhone();
        return account(phone, post("/api/v1/auth/register", null, person(phone, verifiedPhone(phone))));
    }

    /** A driver who has just applied: not approved yet. */
    public Account driver() {
        String phone = newPhone();
        return account(phone, registerDriver(phone, newPlate(), newLicense()));
    }

    public Answer registerDriver(String phone, String plate, String license) {
        return post("/api/v1/auth/register/driver", null, driverSignUp(phone, verifiedPhone(phone), plate, license));
    }

    public static Map<String, Object> driverSignUp(String phone, String verificationToken, String plate, String license) {
        Map<String, Object> body = person(phone, verificationToken);
        body.putAll(Map.of("vehicleTier", "MINI", "vehiclePlate", plate, "vehicleModel", "Swift Dzire", "licenseNumber", license));
        return body;
    }

    private static Map<String, Object> person(String phone, String verificationToken) {
        return new HashMap<>(Map.of("phone", phone, "fullName", "Ravi Kumar", "password", PASSWORD, "cityId", "BLR",
                "verificationToken", verificationToken));
    }

    private static Account account(String phone, Answer created) {
        assertThat(created.status()).as(created.text()).isEqualTo(201);
        return new Account(UUID.fromString(created.body().path("userId").asString()), phone, created.body().path("accessToken").asString());
    }

    /** Also for admins, who need a code from the phone after the password. */
    public String login(String phone, String password) {
        redis.delete("dev:sms:" + phone);
        Answer answer = post("/api/v1/auth/login", null, Map.of("phone", phone, "password", password));
        if (answer.status() == 202) {
            answer = post("/api/v1/auth/login/code", null, Map.of("challengeToken", answer.body().path("challengeToken").asString(), "code", smsCode(phone)));
        }
        assertThat(answer.status()).as(answer.text()).isEqualTo(200);
        return answer.body().path("accessToken").asString();
    }

    /** The whole SMS step: request a code, read it from the dev outbox, exchange it for a verification token. */
    public String verifiedPhone(String phone) {
        redis.delete("dev:sms:" + phone);
        assertThat(post("/api/v1/auth/otp/request", null, Map.of("phone", phone)).status()).isEqualTo(202);
        return post("/api/v1/auth/otp/verify", null, Map.of("phone", phone, "code", smsCode(phone))).body().path("verificationToken").asString();
    }

    /** The code in the latest text to this number. It arrives a moment after the request was answered. */
    public String smsCode(String phone) {
        return sms(phone).substring(0, 6);
    }

    public String sms(String phone) {
        Road.await("an SMS to " + phone, () -> redis.hasKey("dev:sms:" + phone));
        return redis.opsForValue().get("dev:sms:" + phone);
    }

    public static String newPhone() {
        return "+9198" + "%08d".formatted(ThreadLocalRandom.current().nextInt(100_000_000));
    }

    public static String newPlate() {
        return "KA%02dZ%06d".formatted(ThreadLocalRandom.current().nextInt(100), ThreadLocalRandom.current().nextInt(1_000_000));
    }

    public static String newLicense() {
        return "KA01%011d".formatted(ThreadLocalRandom.current().nextLong(100_000_000_000L));
    }

    private Answer send(String path, String token, HttpRequest.Builder request) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        request.uri(URI.create(base + path)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").header("X-Captcha-Token", captchaToken)
                // A new client address every time: the login risk counters never add up.
                .header("x-envoy-external-address", "198.51." + random.nextInt(256) + "." + random.nextInt(1, 255));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            boolean json = response.headers().firstValue("Content-Type").orElse("").contains("json");
            JsonNode body = json ? JSON.readTree(response.body()) : JSON.createObjectNode();
            return new Answer(response.statusCode(), body, response.body());
        } catch (Exception e) {
            throw new AssertionError(path, e);
        }
    }

    private static HttpRequest.BodyPublisher json(Map<String, ?> body) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
    }
}
