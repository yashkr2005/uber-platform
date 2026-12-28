package com.uber.auth;

import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.uber.auth.crypto.PhoneNumbers;
import com.uber.auth.crypto.PiiCipher;
import com.uber.common.id.UuidV7;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import com.uber.support.TestKeys;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sign-up, login, tokens, step-up CAPTCHA and the cache-penetration shield,
 * through real HTTP against the running service, PostgreSQL (via PgBouncer)
 * and Redis. Every test uses its own phone numbers and client addresses, so
 * the risk counters of one test never affect another.
 */
@ExtendWith(OutputCaptureExtension.class)
class AuthApiIT extends IntegrationTest {

    private static final String PASSWORD = "correct horse battery staple";

    @Autowired
    @AsAdmin
    JdbcTemplate jdbc;

    @Autowired
    @AsAdmin
    StringRedisTemplate redis;

    @Autowired
    PiiCipher pii;

    @Autowired
    com.uber.auth.user.UserIdBloomFilter bloom;

    @Autowired
    MeterRegistry meters;

    @Autowired
    com.uber.auth.crypto.PasswordHasher passwords;

    @Autowired
    CircuitBreaker redisCircuitBreaker;

    @Autowired
    EntityManagerFactory entityManagerFactory;

    @Value("${local.server.port}")
    int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    // --- Sign-up ---------------------------------------------------------------

    @Test
    void signUpStoresOnlyProtectedPhoneDataAndAnArgon2idHash() throws Exception {
        String phone = newPhone();
        HttpResponse<String> response = post("/api/v1/auth/register", Map.of(
                "phone", spaced(phone), "fullName", "Asha Rao", "password", PASSWORD, "cityId", "blr",
                "verificationToken", verifyPhone(spaced(phone)),
                "role", "ADMIN"), newAddress());   // "role" must be ignored (mass assignment)

        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode body = json.readTree(response.body());
        UUID id = UUID.fromString(body.path("userId").asString());
        assertThat(id.version()).as("UUIDv7").isEqualTo(7);
        assertThat(body.path("role").asString()).isEqualTo("RIDER");
        assertThat(body.path("tokenType").asString()).isEqualTo("Bearer");
        assertThat(body.path("expiresIn").asLong()).isEqualTo(900);

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT role, phone_hash, phone_encrypted, pii_key_version, password_hash, city_id FROM users WHERE id = ?", id);
        assertThat(row.get("role")).isEqualTo("RIDER");
        assertThat(row.get("city_id")).isEqualTo("BLR");
        assertThat(row.get("phone_hash")).as("HMAC with the pepper, of the normalized number")
                .isEqualTo(hmac(phone)).isNotEqualTo(sha256(phone));
        byte[] sealed = (byte[]) row.get("phone_encrypted");
        assertThat(new String(sealed, StandardCharsets.ISO_8859_1)).as("no plaintext digits in the column")
                .doesNotContain(phone.substring(1));
        assertThat(pii.decrypt(sealed, id)).isEqualTo(phone);
        assertThat(((Number) row.get("pii_key_version")).intValue()).isEqualTo(1);
        assertThat((String) row.get("password_hash")).startsWith("$argon2id$v=19$m=19456,t=2,p=1$");

        HttpResponse<String> again = post("/api/v1/auth/register", Map.of(
                "phone", phone, "fullName", "Someone Else", "password", PASSWORD, "cityId", "BLR",
                "verificationToken", verifyPhone(phone)), newAddress());
        assertThat(again.statusCode()).as("same number in another format is the same account").isEqualTo(409);
        assertThat(code(again)).isEqualTo("ACCOUNT_ALREADY_EXISTS");
    }

    @Test
    void badSignUpsAreRefusedWithoutEchoingTheInput() throws Exception {
        HttpResponse<String> noPlus = post("/api/v1/auth/register", Map.of(
                "phone", "919876543210", "fullName", "Asha", "password", PASSWORD, "cityId", "BLR",
                "verificationToken", "x"), newAddress());
        assertThat(noPlus.statusCode()).isEqualTo(400);
        assertThat(code(noPlus)).isEqualTo("INVALID_PHONE");

        String secretPassword = "short7!";
        HttpResponse<String> weak = post("/api/v1/auth/register", Map.of(
                "phone", newPhone(), "fullName", "Asha\nINFO fake log line", "password", secretPassword, "cityId", "B",
                "verificationToken", "x"),
                newAddress());
        assertThat(weak.statusCode()).isEqualTo(400);
        assertThat(code(weak)).isEqualTo("VALIDATION_FAILED");
        assertThat(weak.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(json.readTree(weak.body()).path("fields").toString())
                .contains("password", "fullName", "cityId");
        assertThat(weak.body()).as("the rejected values are never echoed").doesNotContain(secretPassword, "fake log line");
        assertThat(json.readTree(weak.body()).path("request_id").asString()).isNotBlank();
    }

    // --- Phone verification (SMS code) -----------------------------------------

    @Test
    void signUpNeedsTheCodeSentToThatNumber() throws Exception {
        String phone = newPhone();
        HttpResponse<String> unverified = post("/api/v1/auth/register", signUp(phone, "made-up-token"), newAddress());
        assertThat(unverified.statusCode()).isEqualTo(400);
        assertThat(code(unverified)).isEqualTo("PHONE_NOT_VERIFIED");

        String otherNumbersToken = verifyPhone(newPhone());
        assertThat(code(post("/api/v1/auth/register", signUp(phone, otherNumbersToken), newAddress())))
                .as("a token only works for the number it was sent to").isEqualTo("PHONE_NOT_VERIFIED");

        String token = verifyPhone(phone);
        assertThat(post("/api/v1/auth/register", signUp(phone, token), newAddress()).statusCode()).isEqualTo(201);
        assertThat(code(post("/api/v1/auth/register", signUp(phone, token), newAddress())))
                .as("single use, and no hint that the account now exists").isEqualTo("PHONE_NOT_VERIFIED");
    }

    @Test
    void aCodeAllowsFiveTriesAndWorksOnce() throws Exception {
        String phone = newPhone();
        assertThat(requestCode(phone, "pass", newAddress()).statusCode()).isEqualTo(202);
        String right = smsCode(phone);
        String wrong = "000000".equals(right) ? "111111" : "000000";
        for (int i = 1; i <= 4; i++) {
            assertThat(code(checkCode(phone, wrong))).isEqualTo("INVALID_CODE");
        }
        HttpResponse<String> fifth = checkCode(phone, wrong);
        assertThat(fifth.statusCode()).isEqualTo(429);
        assertThat(code(fifth)).isEqualTo("TOO_MANY_ATTEMPTS");
        assertThat(code(checkCode(phone, right))).as("5 wrong tries delete the code").isEqualTo("CODE_EXPIRED");

        assertThat(requestCode(phone, "pass", newAddress()).statusCode()).isEqualTo(202);
        String fresh = smsCode(phone);
        assertThat(checkCode(phone, fresh).statusCode()).isEqualTo(200);
        assertThat(code(checkCode(phone, fresh))).as("a right code works once").isEqualTo("CODE_EXPIRED");
    }

    @Test
    void codesNeedACaptchaAndAMobileNumberInIndia() throws Exception {
        String phone = newPhone();
        HttpResponse<String> noCaptcha = requestCode(phone, null, newAddress());
        assertThat(noCaptcha.statusCode()).isEqualTo(403);
        assertThat(code(noCaptcha)).isEqualTo("CAPTCHA_REQUIRED");
        assertThat(redis.hasKey("dev:sms:" + phone)).as("no SMS without a CAPTCHA").isFalse();

        // Abroad, a landline in Mumbai, a special number, one digit too few: some of them cost a lot, and none is a rider.
        for (String other : List.of("+447700900123", "+912266778899", "+911800123456", "+91987654321")) {
            assertThat(code(requestCode(other, "pass", newAddress()))).as(other).isEqualTo("UNSUPPORTED_NUMBER");
        }
    }

    @Test
    void aGlobalBudgetCapsTheSmsBill() throws Exception {
        long minute = Instant.now().getEpochSecond() / 60;
        List<String> budgetKeys = List.of("otp:budget:" + minute, "otp:budget:" + (minute + 1));
        budgetKeys.forEach(key -> redis.opsForValue().set(key, "300", Duration.ofMinutes(2)));   // as if 300 went out
        try {
            HttpResponse<String> response = requestCode(newPhone(), "pass", newAddress());
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(code(response)).isEqualTo("OTP_UNAVAILABLE");
        } finally {
            redis.delete(budgetKeys);
        }
    }

    /** With a typing mistake here, a driver would be approved and wait for a ride for ever. */
    @Test
    void thereIsNoSignUpForACityWeDoNotServe() throws Exception {
        Map<String, String> signUp = new java.util.HashMap<>(signUp(newPhone(), "x"));
        signUp.put("cityId", "BLT");
        HttpResponse<String> response = post("/api/v1/auth/register", signUp, newAddress());
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(code(response)).isEqualTo("UNKNOWN_CITY");
    }

    @Test
    void redisKeepsNoReadableCodeAndNoToken() throws Exception {
        String phone = newPhone();
        assertThat(requestCode(phone, "pass", newAddress()).statusCode()).isEqualTo(202);
        String code = smsCode(phone);
        String prefix = "otp:{" + hmac(phone) + "}:phone:";

        Map<Object, Object> stored = redis.opsForHash().entries(prefix + "code");
        assertThat(stored).containsKeys("mac", "sealed", "attempts");
        assertThat(stored.toString()).as("an HMAC with the server's pepper, and encrypted for sending it again").doesNotContain(code);

        String token = json.readTree(checkCode(phone, code).body()).path("verificationToken").asString();
        assertThat(redis.opsForValue().get(prefix + "verified")).isEqualTo(sha256(hmac(phone) + ":" + token));
    }

    // --- Login and tokens --------------------------------------------------------

    @Test
    void loginIssuesTokensSignedWithThePublishedKey() throws Exception {
        String phone = newPhone();
        UUID id = register(phone);

        JsonNode tokens = json.readTree(login(phone, PASSWORD, newAddress(), null).body());
        SignedJWT access = SignedJWT.parse(tokens.path("accessToken").asString());

        HttpResponse<String> jwksResponse = get("/.well-known/jwks.json", null);
        assertThat(jwksResponse.statusCode()).isEqualTo(200);
        assertThat(jwksResponse.body()).as("public key only").doesNotContain("\"d\"", "\"p\"", "\"q\"");
        RSAKey published = (RSAKey) JWKSet.parse(jwksResponse.body()).getKeys().getFirst();

        assertThat(access.getHeader().getAlgorithm().getName()).isEqualTo("RS256");
        assertThat(access.getHeader().getKeyID()).isEqualTo(published.getKeyID());
        JWSVerifier verifier = new RSASSAVerifier(published.toRSAPublicKey());
        assertThat(access.verify(verifier)).isTrue();

        JWTClaimsSet claims = access.getJWTClaimsSet();
        assertThat(claims.getIssuer()).isEqualTo("uber-platform");
        assertThat(claims.getAudience()).containsExactly("uber-apps");
        assertThat(claims.getSubject()).isEqualTo(id.toString());
        assertThat(claims.getStringClaim("role")).isEqualTo("RIDER");
        assertThat(Duration.between(claims.getIssueTime().toInstant(), claims.getExpirationTime().toInstant()))
                .isEqualTo(Duration.ofMinutes(15));
        assertThat(claims.toString()).as("no personal data in the token").doesNotContain(phone, "Asha");
    }

    @Test
    void protectedEndpointsNeedAValidToken() throws Exception {
        String phone = newPhone();
        UUID id = register(phone);
        String path = "/api/v1/users/" + id;
        JWTClaimsSet valid = new JWTClaimsSet.Builder()
                .issuer("uber-platform").audience("uber-apps").subject(id.toString()).claim("role", "RIDER")
                .issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(300))).build();

        HttpResponse<String> none = get(path, null);
        assertThat(none.statusCode()).isEqualTo(401);
        assertThat(code(none)).isEqualTo("UNAUTHENTICATED");
        assertThat(none.headers().firstValue("WWW-Authenticate")).hasValueSatisfying(h -> assertThat(h).startsWith("Bearer"));

        assertThat(get(path, TestKeys.sign(KEYS.stranger(), valid)).statusCode()).as("signed by another key").isEqualTo(401);
        assertThat(get(path, TestKeys.sign(KEYS.signing(), new JWTClaimsSet.Builder(valid)
                .expirationTime(Date.from(Instant.now().minusSeconds(120))).build())).statusCode()).as("expired").isEqualTo(401);
        assertThat(get(path, TestKeys.sign(KEYS.signing(), new JWTClaimsSet.Builder(valid)
                .audience("someone-else").build())).statusCode()).as("other audience").isEqualTo(401);
        assertThat(get(path, TestKeys.sign(KEYS.signing(), new JWTClaimsSet.Builder(valid)
                .issuer("evil").build())).statusCode()).as("other issuer").isEqualTo(401);
        String unsigned = new com.nimbusds.jwt.PlainJWT(valid).serialize();
        assertThat(get(path, unsigned).statusCode()).as("alg=none").isEqualTo(401);

        HttpResponse<String> ok = get(path, TestKeys.sign(KEYS.signing(), valid));
        assertThat(ok.statusCode()).isEqualTo(200);
        JsonNode profile = json.readTree(ok.body());
        assertThat(profile.path("displayName").asString()).as("first name only").isEqualTo("Asha");
        assertThat(ok.body()).doesNotContain("Rao", phone, "password", "phone");
    }

    // --- Cache-penetration shield ------------------------------------------------

    @Test
    void unknownUserIdsAreAnsweredWithoutTheDatabase() throws Exception {
        String token = accessToken(newPhone());
        awaitBloomFilter();
        long statements = statements();
        double rejected = lookups("bloom_rejected");

        for (int i = 0; i < 20; i++) {
            HttpResponse<String> response = get("/api/v1/users/" + UuidV7.next(), token);
            assertThat(response.statusCode()).isEqualTo(404);
            assertThat(code(response)).isEqualTo("USER_NOT_FOUND");
        }

        assertThat(statements()).as("no SQL for 20 made-up IDs").isEqualTo(statements);
        assertThat(lookups("bloom_rejected") - rejected).isEqualTo(20);
    }

    @Test
    void aBloomFalsePositiveCostsOneQueryThenTheNullMarkerAnswers() throws Exception {
        String token = accessToken(newPhone());
        awaitBloomFilter();
        UUID ghost = UuidV7.next();
        bloom.add(ghost);   // in the filter, not in the database: exactly what a false positive is

        long before = statements();
        assertThat(get("/api/v1/users/" + ghost, token).statusCode()).isEqualTo(404);
        long afterFirst = statements();
        assertThat(get("/api/v1/users/" + ghost, token).statusCode()).isEqualTo(404);
        assertThat(get("/api/v1/users/" + ghost, token).statusCode()).isEqualTo(404);

        assertThat(afterFirst - before).as("first lookup asks the database once").isEqualTo(1);
        assertThat(statements()).as("then the NULL marker answers").isEqualTo(afterFirst);
        assertThat(redis.opsForValue().get("cache:user:" + ghost)).isEqualTo("NULL");
        assertThat(redis.getExpire("cache:user:" + ghost)).isBetween(1L, 60L);
    }

    @Test
    void aNewUserIsInTheFilterRightAfterSignUp() throws Exception {
        awaitBloomFilter();
        String phone = newPhone();
        UUID id = register(phone);

        assertThat(bloomContains(id)).isTrue();
        assertThat(get("/api/v1/users/" + id, login(phone)).statusCode()).isEqualTo(200);
    }

    @Test
    void aLostBloomFilterFallsBackToTheDatabaseAndIsRebuilt() throws Exception {
        String phone = newPhone();
        UUID id = register(phone);
        String token = login(phone);
        awaitBloomFilter();

        redis.delete("bf:users");   // what a Redis restart does: the filter is gone
        assertThat(get("/api/v1/users/" + id, token).statusCode()).as("existing user still found").isEqualTo(200);

        awaitBloomFilter();
        assertThat(bloomContains(id)).as("rebuilt from PostgreSQL, including this user").isTrue();
        assertThat(bloomContains(UuidV7.next())).isFalse();
    }

    // --- Step-up CAPTCHA ---------------------------------------------------------

    /** The fake answers the first call too late, as Cloudflare does to a new JVM. */
    @Test
    void aNewPodConnectsToCloudflareBeforeItIsReady() {
        assertThat(TURNSTILE.warmUps()).as("asked again after the slow first call").isGreaterThanOrEqualTo(2);
    }

    @Test
    void threeWrongPasswordsRequireACaptchaFirst() throws Exception {
        String phone = newPhone();
        register(phone);
        String address = newAddress();

        for (int i = 0; i < 3; i++) {
            HttpResponse<String> wrong = login(phone, "wrong password " + i, address, null);
            assertThat(wrong.statusCode()).isEqualTo(401);
            assertThat(code(wrong)).isEqualTo("INVALID_CREDENTIALS");
        }

        HttpResponse<String> challenged = login(phone, PASSWORD, address, null);
        assertThat(challenged.statusCode()).as("even the right password needs the CAPTCHA now").isEqualTo(403);
        assertThat(code(challenged)).isEqualTo("CAPTCHA_REQUIRED");
        assertThat(login(phone, PASSWORD, address, "forged").statusCode()).isEqualTo(403);

        HttpResponse<String> solved = login(phone, PASSWORD, address, "pass");
        assertThat(solved.statusCode()).isEqualTo(200);
        assertThat(TURNSTILE.lastRemoteIp()).as("Cloudflare is told the real client address").isEqualTo(address);
        assertThat(login(phone, PASSWORD, address, null).statusCode()).as("success clears the phone's counter").isEqualTo(200);
    }

    @Test
    void captchaCheckFailsClosedWhenTheProviderIsSlow() throws Exception {
        String phone = newPhone();
        register(phone);
        String address = newAddress();
        for (int i = 0; i < 3; i++) {
            login(phone, "wrong", address, null);
        }

        long started = System.nanoTime();
        HttpResponse<String> response = login(phone, PASSWORD, address, "slow");
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(response.statusCode()).as("not 403: the token was fine, sending the user back to the CAPTCHA would not help").isEqualTo(503);
        assertThat(response.body()).contains("CAPTCHA_UNAVAILABLE");
        assertThat(response.headers().firstValue("Retry-After")).isPresent();
        assertThat(took).as("gives up after 1.5 s, before Envoy does; the provider takes 3 s").isLessThan(Duration.ofMillis(2_450));
    }

    @Test
    void theAddressCounterUsesTheRealClientAddress() throws Exception {
        String busyAddress = newAddress();
        for (int i = 0; i < 10; i++) {   // 10 different unknown phones from one address
            assertThat(login(newPhone(), "guess", busyAddress, null).statusCode()).isEqualTo(401);
        }

        assertThat(code(login(newPhone(), "guess", busyAddress, null))).isEqualTo("CAPTCHA_REQUIRED");
        assertThat(login(newPhone(), "guess", newAddress(), null).statusCode())
                .as("another client behind the same proxy is not challenged").isEqualTo(401);
    }

    /** A botnet: another phone and another address for each try, so neither of the other counters sees it. */
    @Test
    void manyFailedLoginsOfEverybodyAskEverybodyForACaptchaBeforeAnyHashing() throws Exception {
        String phone = newPhone();
        register(phone);
        redis.opsForValue().set("risk:login:all", "119", Duration.ofMinutes(1));
        try {
            assertThat(login(newPhone(), "guess", newAddress(), null).statusCode()).as("number 120").isEqualTo(401);
            assertThat(redis.getExpire("risk:login:all")).as("the minute does not start again").isBetween(1L, 60L);

            double hashes = meters.counter("auth.password.operations", "operation", "verify").count();
            double challenges = meters.counter("auth.login.challenges", "why", "everybody").count();
            for (int i = 0; i < 5; i++) {
                assertThat(code(login(newPhone(), "guess", newAddress(), null))).isEqualTo("CAPTCHA_REQUIRED");
            }
            assertThat(meters.counter("auth.password.operations", "operation", "verify").count()).as("turned away before the expensive part").isEqualTo(hashes);
            assertThat(meters.counter("auth.login.challenges", "why", "everybody").count() - challenges).isEqualTo(5);

            assertThat(code(login(phone, PASSWORD, newAddress(), null))).isEqualTo("CAPTCHA_REQUIRED");
            assertThat(login(phone, PASSWORD, newAddress(), "pass").statusCode()).as("people solve it, and are in").isEqualTo(200);
        } finally {
            redis.delete("risk:login:all");
        }
        assertThat(login(phone, PASSWORD, newAddress(), null).statusCode()).as("when it is over, nobody is asked any more").isEqualTo(200);
    }

    /** In a flood most tries find no time at all. They count for everybody together, and against no phone and no address. */
    @Test
    void triesThatFindNoTimeAreAFloodToo() throws Exception {
        String phone = newPhone();
        String address = newAddress();
        Semaphore slots = (Semaphore) ReflectionTestUtils.getField(passwords, "slots");
        redis.opsForValue().set("risk:login:all", "119", Duration.ofMinutes(1));
        int all = slots.drainPermits();
        try {
            assertThat(code(login(phone, PASSWORD, address, null))).isEqualTo("AUTH_BUSY");
            assertThat(redis.opsForValue().get("risk:login:all")).isEqualTo("120");
            assertThat(redis.hasKey("risk:login:phone:" + hmac(phone))).isFalse();
            assertThat(redis.hasKey("risk:login:ip:" + address)).isFalse();
            assertThat(code(login(phone, PASSWORD, address, null))).as("and now nobody waits for a turn any more").isEqualTo("CAPTCHA_REQUIRED");
        } finally {
            slots.release(all);
            redis.delete("risk:login:all");
        }
    }

    @Test
    void anUnknownPhoneCostsTheSameArgon2idWorkAsAWrongPassword() throws Exception {
        double before = meters.counter("auth.password.operations", "operation", "verify").count();
        HttpResponse<String> response = login(newPhone(), PASSWORD, newAddress(), null);

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(code(response)).as("same answer as a wrong password").isEqualTo("INVALID_CREDENTIALS");
        assertThat(meters.counter("auth.password.operations", "operation", "verify").count() - before)
                .as("one full Argon2id check ran anyway").isEqualTo(1);
    }

    // --- Refresh-token rotation --------------------------------------------------

    @Test
    void refreshRotatesAndReuseAfterTheGraceWindowEndsTheWholeSession() throws Exception {
        String phone = newPhone();
        register(phone);
        String first = json.readTree(login(phone, PASSWORD, newAddress(), null).body()).path("refreshToken").asString();

        HttpResponse<String> r1 = refresh(first);
        assertThat(r1.statusCode()).isEqualTo(200);
        String second = json.readTree(r1.body()).path("refreshToken").asString();
        assertThat(second).isNotEqualTo(first);
        assertThat(json.readTree(r1.body()).path("accessToken").asString()).isNotBlank();

        String sessionKey = "auth:session:" + second.substring(0, 36);
        assertThat(redis.opsForHash().entries(sessionKey).toString())
                .as("Redis holds hashes and a sealed copy, never a usable token")
                .doesNotContain(second, first).contains(sha256(second), sha256(first));

        endGraceWindow(sessionKey);
        HttpResponse<String> replay = refresh(first);   // e.g. a thief with a copied token
        assertThat(replay.statusCode()).isEqualTo(401);
        assertThat(code(replay)).isEqualTo("REFRESH_TOKEN_REUSED");
        assertThat(refresh(second).statusCode()).as("the newer token dies too").isEqualTo(401);
        assertThat(redis.hasKey(sessionKey)).isFalse();

        assertThat(code(refresh("not-a-token"))).isEqualTo("INVALID_REFRESH_TOKEN");
    }

    /** Postgres is away for a moment. The app hears "try again", and the token it has must still be good then. */
    @Test
    void anOutageOfTheDatabaseUsesNoTokenUp() throws Exception {
        String phone = newPhone();
        register(phone);
        String token = json.readTree(login(phone, PASSWORD, newAddress(), null).body()).path("refreshToken").asString();
        String sessionKey = "auth:session:" + token.substring(0, 36);
        POSTGRES.getDockerClient().pauseContainerCmd(POSTGRES.getContainerId()).exec();
        try {
            assertThat(refresh(token).statusCode()).isEqualTo(503);
        } finally {
            POSTGRES.getDockerClient().unpauseContainerCmd(POSTGRES.getContainerId()).exec();
        }
        assertThat(redis.opsForHash().get(sessionKey, "current")).as("nothing was swapped").isEqualTo(sha256(token));
        Road.await("logged in still", () -> {
            try {
                return refresh(token).statusCode() == 200;
            } catch (Exception e) {
                return false;
            }
        });
    }

    /**
     * An app waking up sends several requests at once; all find the access token
     * expired and refresh with the same token. None of them may look like theft.
     */
    @Test
    void parallelRefreshesFromOneAppAllGetTheSameNewToken() throws Exception {
        String phone = newPhone();
        register(phone);
        String token = json.readTree(login(phone, PASSWORD, newAddress(), null).body()).path("refreshToken").asString();

        List<Callable<HttpResponse<String>>> calls = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            calls.add(() -> refresh(token));
        }
        List<Integer> statuses = new ArrayList<>();
        Set<String> newTokens = new HashSet<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Future<HttpResponse<String>> f : pool.invokeAll(calls)) {
                statuses.add(f.get().statusCode());
                JsonNode body = json.readTree(f.get().body());
                newTokens.add(body.path("refreshToken").asString());
                assertThat(body.path("accessToken").asString()).isNotBlank();
            }
        }
        assertThat(statuses).as("no refresh looks like theft").containsOnly(200);
        assertThat(newTokens).as("one swap (atomic Lua); the others got the same token").hasSize(1);

        String shared = newTokens.iterator().next();
        String sessionKey = "auth:session:" + shared.substring(0, 36);
        assertThat(redis.opsForHash().get(sessionKey, "current")).isEqualTo(sha256(shared));
        assertThat(refresh(shared).statusCode()).as("the session lives on").isEqualTo(200);
    }

    @Test
    void theGraceWindowOnlyCoversTheLatestSwap() throws Exception {
        String phone = newPhone();
        register(phone);
        String first = json.readTree(login(phone, PASSWORD, newAddress(), null).body()).path("refreshToken").asString();
        String second = json.readTree(refresh(first).body()).path("refreshToken").asString();
        String third = json.readTree(refresh(second).body()).path("refreshToken").asString();

        assertThat(code(refresh(first))).as("two swaps old: theft, even within 10 s").isEqualTo("REFRESH_TOKEN_REUSED");
        assertThat(refresh(third).statusCode()).isEqualTo(401);
    }

    @Test
    void logoutEndsTheSession() throws Exception {
        String phone = newPhone();
        register(phone);
        String token = json.readTree(login(phone, PASSWORD, newAddress(), null).body()).path("refreshToken").asString();

        assertThat(post("/api/v1/auth/logout", Map.of("refreshToken", token), newAddress()).statusCode()).isEqualTo(204);
        assertThat(refresh(token).statusCode()).isEqualTo(401);
    }

    // --- Redis outage ---------------------------------------------------------------

    /**
     * Pauses Redis: connections stay open but nothing answers, the worst case
     * (no quick "connection refused"). Sessions and risk counters live in Redis,
     * so logins and refreshes stop, with a quick 503 that says when to retry;
     * a refresh must not answer 401, or the app would throw its token away.
     * Requests that only need an access token keep working.
     */
    @Test
    void aRedisOutageIsAQuickRetryable503AndLoggedInUsersKeepWorking() throws Exception {
        String phone = newPhone();
        UUID userId = register(phone);
        JsonNode tokens = json.readTree(login(phone, PASSWORD, newAddress(), null).body());
        String access = tokens.path("accessToken").asString();
        String refreshToken = tokens.path("refreshToken").asString();

        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            long started = System.nanoTime();
            HttpResponse<String> loginDuringOutage = login(phone, PASSWORD, newAddress(), null);
            long loginMillis = (System.nanoTime() - started) / 1_000_000;
            assertThat(loginDuringOutage.statusCode()).isEqualTo(503);
            assertThat(code(loginDuringOutage)).isEqualTo("DEPENDENCY_UNAVAILABLE");
            assertThat(loginDuringOutage.headers().firstValue("Retry-After")).hasValue("5");
            assertThat(loginMillis).as("well inside Envoy's 2.5 s timeout for auth calls").isLessThan(1_500);

            HttpResponse<String> refreshDuringOutage = refresh(refreshToken);
            assertThat(refreshDuringOutage.statusCode()).as("503, not 401: the app keeps its token").isEqualTo(503);

            assertThat(get("/api/v1/users/" + userId, access).statusCode())
                    .as("a logged-in user's request is answered from the database").isEqualTo(200);

            // Some more failed calls, until most calls of the last five seconds have failed: then the breaker
            // is open, and calls no longer wait for Redis' timeout.
            for (int i = 0; i < 12 && redisCircuitBreaker.getState() == CircuitBreaker.State.CLOSED; i++) {
                assertThat(refresh(refreshToken).statusCode()).isEqualTo(503);
            }
            assertThat(redisCircuitBreaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
            started = System.nanoTime();
            HttpResponse<String> fastLogin = login(phone, PASSWORD, newAddress(), null);
            assertThat(fastLogin.statusCode()).isEqualTo(503);
            assertThat((System.nanoTime() - started) / 1_000_000).as("open breaker: 503 at once").isLessThan(250);
            started = System.nanoTime();
            assertThat(get("/api/v1/users/" + userId, access).statusCode()).isEqualTo(200);
            assertThat((System.nanoTime() - started) / 1_000_000).as("open breaker: straight to Postgres").isLessThan(400);
        } finally {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        awaitLoginWorks(phone);   // trial calls after the breaker's pause close it again
        assertThat(redisCircuitBreaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        // The timed-out refresh may still have run once Redis woke up (it was already
        // sent). Either way the app's retry, within the grace window, keeps the session.
        HttpResponse<String> retry = refresh(refreshToken);
        assertThat(retry.statusCode()).as(retry.body()).isEqualTo(200);
    }

    // --- Log hygiene ---------------------------------------------------------------

    @Test
    void logsNeverContainPhoneNumbersPasswordsOrTokens(CapturedOutput output) throws Exception {
        String phone = newPhone();
        assertThat(requestCode(phone, "pass", newAddress()).statusCode()).isEqualTo(202);
        String smsCode = smsCode(phone);
        String verificationToken = json.readTree(checkCode(phone, smsCode).body()).path("verificationToken").asString();
        assertThat(post("/api/v1/auth/register", signUp(phone, verificationToken), newAddress()).statusCode()).isEqualTo(201);
        String address = newAddress();
        login(phone, "a wrong password", address, null);
        JsonNode tokens = json.readTree(login(phone, PASSWORD, address, null).body());
        refresh(tokens.path("refreshToken").asString());

        // Without the timestamps: a code's six digits can appear among their nanoseconds by chance.
        assertThat(output.getAll().replaceAll("\"@timestamp\":\"[^\"]*\"", ""))
                .contains("otp_sent", "otp_verified", "user_registered", "user_logged_in", "login_failed")
                .doesNotContain(phone, phone.substring(1), PASSWORD, "a wrong password", smsCode, verificationToken,
                        tokens.path("accessToken").asString(), tokens.path("refreshToken").asString(), KEYS.phonePepper());
    }

    // --- helpers -------------------------------------------------------------------

    private UUID register(String phone) throws Exception {
        HttpResponse<String> response = post("/api/v1/auth/register", signUp(phone, verifyPhone(phone)), newAddress());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return UUID.fromString(json.readTree(response.body()).path("userId").asString());
    }

    private static Map<String, String> signUp(String phone, String verificationToken) {
        return Map.of("phone", phone, "fullName", "Asha Rao", "password", PASSWORD, "cityId", "BLR",
                "verificationToken", verificationToken);
    }

    /** The whole SMS step: request a code, read it from the dev outbox, exchange it for a verification token. */
    private String verifyPhone(String phone) throws Exception {
        HttpResponse<String> sent = requestCode(phone, "pass", newAddress());
        assertThat(sent.statusCode()).as(sent.body()).isEqualTo(202);
        HttpResponse<String> checked = checkCode(phone, smsCode(phone));
        assertThat(checked.statusCode()).as(checked.body()).isEqualTo(200);
        return json.readTree(checked.body()).path("verificationToken").asString();
    }

    private HttpResponse<String> requestCode(String phone, String captchaToken, String clientAddress) throws Exception {
        PhoneNumbers.normalize(phone).ifPresent(number -> redis.delete("dev:sms:" + number));
        HttpRequest.Builder request = jsonPost("/api/v1/auth/otp/request", Map.of("phone", phone), clientAddress);
        if (captchaToken != null) {
            request.header("X-Captcha-Token", captchaToken);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> checkCode(String phone, String code) throws Exception {
        return post("/api/v1/auth/otp/verify", Map.of("phone", phone, "code", code), newAddress());
    }

    /** The code from the text the dev outbox kept ("123456 is your verification code ..."). */
    private String smsCode(String phone) {
        String key = "dev:sms:" + PhoneNumbers.normalize(phone).orElseThrow();
        Road.await("an SMS", () -> redis.hasKey(key));   // sent by a worker, a moment after the answer
        return redis.opsForValue().get(key).substring(0, 6);
    }

    private void awaitLoginWorks(String phone) throws Exception {
        for (Instant deadline = Instant.now().plusSeconds(15); Instant.now().isBefore(deadline); Thread.sleep(250)) {
            if (login(phone, PASSWORD, newAddress(), null).statusCode() == 200) {
                return;
            }
        }
        throw new AssertionError("logins did not recover within 15 s after Redis came back");
    }

    /** Registers a new user and returns an access token for it. */
    private String accessToken(String phone) throws Exception {
        register(phone);
        return login(phone);
    }

    /** Logs an existing user in and returns the access token. */
    private String login(String phone) throws Exception {
        return json.readTree(login(phone, PASSWORD, newAddress(), null).body()).path("accessToken").asString();
    }

    private HttpResponse<String> login(String phone, String password, String clientAddress, String captchaToken) throws Exception {
        HttpRequest.Builder request = jsonPost("/api/v1/auth/login", Map.of("phone", phone, "password", password), clientAddress);
        if (captchaToken != null) {
            request.header("X-Captcha-Token", captchaToken);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** As if minutes had passed since the last swap. */
    private void endGraceWindow(String sessionKey) {
        redis.opsForHash().put(sessionKey, "rotated_at", "0");
    }

    private HttpResponse<String> refresh(String refreshToken) throws Exception {
        return post("/api/v1/auth/refresh", Map.of("refreshToken", refreshToken), newAddress());
    }

    private HttpResponse<String> post(String path, Map<String, String> body, String clientAddress) throws Exception {
        return http.send(jsonPost(path, body, clientAddress).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The client's address as Envoy sends it; the app trusts it from a private-network proxy (here: localhost). */
    private HttpRequest.Builder jsonPost(String path, Map<String, String> body, String clientAddress) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("x-envoy-external-address", clientAddress)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
    }

    private HttpResponse<String> get(String path, String bearer) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String code(HttpResponse<String> response) {
        return json.readTree(response.body()).path("code").asString();
    }

    private long statements() {
        return entityManagerFactory.unwrap(SessionFactory.class).getStatistics().getPrepareStatementCount();
    }

    private double lookups(String result) {
        return meters.counter("user.profile.lookups", "result", result).count();
    }

    private boolean bloomContains(UUID id) {
        return bloom.check(id) == com.uber.auth.user.UserIdBloomFilter.Answer.MAYBE_PRESENT;
    }

    private void awaitBloomFilter() throws InterruptedException {
        for (Instant deadline = Instant.now().plusSeconds(15); Instant.now().isBefore(deadline); Thread.sleep(100)) {
            if (Boolean.TRUE.equals(redis.hasKey("bf:users"))) {
                return;
            }
        }
        throw new AssertionError("bf:users was not (re)built within 15 s");
    }

    /** +91 99 and 8 random digits: a new, valid number for every call. */
    private static String newPhone() {
        return "+9199" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
    }

    private static String spaced(String phone) {
        return phone.substring(0, 3) + " " + phone.substring(3, 8) + "-" + phone.substring(8);
    }

    /** A documentation-range address (TEST-NET-3), new for every call. */
    private static String newAddress() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        return "203.0." + random.nextInt(256) + "." + random.nextInt(1, 255);
    }

    private static String hmac(String phone) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(Base64.getDecoder().decode(KEYS.phonePepper()), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(phone.getBytes(StandardCharsets.UTF_8)));
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    /** The rehearsal at the start (Accounts.warmUp) goes through everything a sign-up does, and leaves nothing behind. */
    @Test
    void theRehearsalCreatesNobody(CapturedOutput log, @Autowired com.uber.auth.user.Accounts accounts) {
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(accounts, "warmUp");
        assertThat(log.getAll()).doesNotContain("accounts_not_warmed_up");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE full_name = 'Nobody'", Integer.class)).isZero();
    }
}
