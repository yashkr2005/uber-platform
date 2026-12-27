package com.uber.auth.account;

import com.uber.auth.crypto.PhoneNumbers;
import com.uber.pricing.VehicleTier;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Account;
import com.uber.support.TestApi.Answer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.uber.support.TestApi.newLicense;
import static com.uber.support.TestApi.newPhone;
import static com.uber.support.TestApi.newPlate;
import static org.assertj.core.api.Assertions.assertThat;

/** "My account": new password, forgotten password, new address, log out everywhere, delete. And that old tokens end at once. */
class MyAccountIT extends IntegrationTest {

    private static final String PASSWORD = TestApi.PASSWORD;   // the account's; the one of IntegrationTest is the database's
    private static final String NEW_PASSWORD = "another good passphrase";

    @Autowired
    @AsAdmin
    JdbcTemplate jdbc;
    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    @Autowired
    Road road;
    @Autowired
    PhoneNumbers phones;
    @Value("${local.server.port}")
    int port;

    private TestApi api;

    @BeforeEach
    void setUp() {
        api = new TestApi(port, redis);
        road.clear(GATEWAY);
    }

    private Answer login(String phone, String password) {
        return api.post("/api/v1/auth/login", null, Map.of("phone", phone, "password", password));
    }

    private int me(String token) {
        return api.get("/api/v1/me", token).status();
    }

    private Answer refresh(Answer tokens) {
        return api.post("/api/v1/auth/refresh", null, Map.of("refreshToken", tokens.body().path("refreshToken").asString()));
    }

    private static String access(Answer tokens) {
        return tokens.body().path("accessToken").asString();
    }

    /** What Redis knows of ended logins, as after a restart: nothing. */
    private void redisForgets(UUID user) {
        redis.delete("auth:gen:{" + user + "}");
    }

    // --- A new password -----------------------------------------------------------------

    @Test
    void aNewPasswordEndsEveryOtherLoginAtOnce() {
        Account rider = api.rider();
        Answer thief = login(rider.phone(), PASSWORD);
        road.connect(rider.id());
        assertThat(me(access(thief))).isEqualTo(200);
        redis.delete("dev:sms:" + rider.phone());

        Answer changed = api.post("/api/v1/me/password", rider.token(), Map.of("currentPassword", PASSWORD, "newPassword", NEW_PASSWORD));
        assertThat(changed.status()).as(changed.text()).isEqualTo(200);

        assertThat(me(access(thief))).as("the thief's token has 15 minutes left").isEqualTo(401);
        assertThat(refresh(thief).code()).isEqualTo("INVALID_REFRESH_TOKEN");
        assertThat(me(rider.token())).as("the old token of this phone too").isEqualTo(401);
        assertThat(me(access(changed))).as("which goes on with the new one").isEqualTo(200);
        assertThat(refresh(changed).status()).isEqualTo(200);
        assertThat(GATEWAY.endedSessions).singleElement().satisfies(call -> {
            assertThat(call.getUserId()).isEqualTo(rider.id().toString());
            assertThat(call.getGeneration()).isEqualTo(1);
        });

        assertThat(login(rider.phone(), PASSWORD).status()).isEqualTo(401);
        assertThat(login(rider.phone(), NEW_PASSWORD).status()).isEqualTo(200);
        assertThat(api.sms(rider.phone())).as("the owner is told").startsWith("The password of your account was changed");
    }

    @Test
    void theOldPasswordIsNeededAndGuessingItGetsHard() {
        Account rider = api.rider();
        Map<String, String> guess = Map.of("currentPassword", "a guess", "newPassword", NEW_PASSWORD);
        for (int i = 0; i < 3; i++) {
            Answer wrong = api.post("/api/v1/me/password", rider.token(), guess);
            assertThat(wrong.status()).as("not 401: the app would think its token is over").isEqualTo(403);
            assertThat(wrong.code()).isEqualTo("WRONG_PASSWORD");
        }
        Answer challenged = api.withoutCaptcha().post("/api/v1/me/password", rider.token(), Map.of("currentPassword", PASSWORD, "newPassword", NEW_PASSWORD));
        assertThat(challenged.code()).as("now even the right one needs a CAPTCHA").isEqualTo("CAPTCHA_REQUIRED");
        assertThat(redis.opsForValue().get("risk:login:phone:" + phones.hash(rider.phone()))).as("the same count as for the login").isEqualTo("3");
        assertThat(api.post("/api/v1/me/password", rider.token(), Map.of("currentPassword", PASSWORD, "newPassword", "short")).code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(api.post("/api/v1/me/deletion", rider.token(), Map.of("password", "a guess")).code()).isEqualTo("WRONG_PASSWORD");
        assertThat(login(rider.phone(), PASSWORD).status()).as("nothing has changed").isEqualTo(200);
    }

    @Test
    void ofTwoChangesAtTheSameMomentOneWins() throws Exception {
        Account rider = api.rider();
        Callable<Answer> first = () -> api.post("/api/v1/me/password", rider.token(), Map.of("currentPassword", PASSWORD, "newPassword", NEW_PASSWORD + 1));
        Callable<Answer> second = () -> api.post("/api/v1/me/password", rider.token(), Map.of("currentPassword", PASSWORD, "newPassword", NEW_PASSWORD + 2));
        List<Integer> statuses;
        try (ExecutorService phones = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = phones.submit(first);
            var b = phones.submit(second);
            statuses = List.of(a.get().status(), b.get().status());
        }
        assertThat(statuses).contains(200).doesNotHaveDuplicates();
        int right = statuses.indexOf(200) + 1;
        assertThat(login(rider.phone(), NEW_PASSWORD + right).status()).isEqualTo(200);
        assertThat(login(rider.phone(), NEW_PASSWORD + (3 - right)).status()).isEqualTo(401);
    }

    // --- Log out everywhere ----------------------------------------------------------------

    @Test
    void logOutEverywhereEndsThisPhoneToo() {
        Account rider = api.rider();
        Answer other = login(rider.phone(), PASSWORD);
        assertThat(api.delete("/api/v1/me/sessions", rider.token()).status()).isEqualTo(204);
        assertThat(me(rider.token())).isEqualTo(401);
        assertThat(me(access(other))).isEqualTo(401);
        assertThat(refresh(other).status()).isEqualTo(401);
        assertThat(me(access(login(rider.phone(), PASSWORD)))).as("a new login works").isEqualTo(200);
    }

    /** Redis keeps nothing when it restarts; the ended logins must not come back to life. */
    @Test
    void afterARestartOfRedisTheEndedLoginsAreNotedAgain() {
        Account rider = api.rider();
        assertThat(api.delete("/api/v1/me/sessions", rider.token()).status()).isEqualTo(204);
        redisForgets(rider.id());
        redis.delete("auth:gen:checked");   // the note of the job that repairs it, which a restart loses as well
        Road.await("the note to be back", () -> redis.hasKey("auth:gen:{" + rider.id() + "}"));
        assertThat(me(rider.token())).isEqualTo(401);
    }

    /** The access token only looks into Redis. The refresh asks Postgres, so nothing depends on Redis' memory for longer than 15 minutes. */
    @Test
    void aRefreshNeedsNoNoteInRedis() {
        Account rider = api.rider();
        Answer other = login(rider.phone(), PASSWORD);
        assertThat(api.delete("/api/v1/me/sessions", rider.token()).status()).isEqualTo(204);
        redisForgets(rider.id());
        assertThat(refresh(other).code()).isEqualTo("INVALID_REFRESH_TOKEN");
    }

    // --- Forgotten password --------------------------------------------------------------------

    @Test
    void aForgottenPasswordIsReplacedWithACodeFromThePhone() {
        Account rider = api.rider();
        redis.delete("dev:sms:" + rider.phone());
        Answer asked = api.post("/api/v1/auth/password/forgot", null, Map.of("phone", rider.phone()));
        assertThat(asked.status()).isEqualTo(202);
        assertThat(asked.text()).isEqualTo("{\"expiresIn\":300,\"resendAfter\":30}");
        String code = api.smsCode(rider.phone());
        String wrong = code.equals("000000") ? "111111" : "000000";
        assertThat(reset(rider.phone(), wrong).code()).isEqualTo("INVALID_CODE");

        redis.delete("dev:sms:" + rider.phone());
        assertThat(reset(rider.phone(), code).status()).isEqualTo(204);
        assertThat(me(rider.token())).as("all phones are logged out").isEqualTo(401);
        assertThat(login(rider.phone(), NEW_PASSWORD).status()).isEqualTo(200);
        assertThat(login(rider.phone(), PASSWORD).status()).isEqualTo(401);
        assertThat(api.sms(rider.phone())).startsWith("The password of your account was changed");
        assertThat(reset(rider.phone(), code).code()).as("a code works once").isEqualTo("CODE_EXPIRED");
    }

    private Answer reset(String phone, String code) {
        return api.post("/api/v1/auth/password/reset", null, Map.of("phone", phone, "code", code, "newPassword", NEW_PASSWORD));
    }

    /** Whoever asks must not learn who has an account. So the difference is only made where nobody sees it. */
    @Test
    void nobodyLearnsWhetherThereIsAnAccount() {
        String stranger = newPhone();
        Account blocked = api.rider();
        jdbc.update("UPDATE users SET is_active = false WHERE id = ?", blocked.id());
        Account admin = api.rider();   // with a number that could get an SMS
        jdbc.update("UPDATE users SET role = 'ADMIN' WHERE id = ?", admin.id());
        for (String phone : List.of(stranger, blocked.phone(), admin.phone())) {
            redis.delete("dev:sms:" + phone);
            Answer asked = api.post("/api/v1/auth/password/forgot", null, Map.of("phone", phone));
            assertThat(asked.status()).isEqualTo(202);
            assertThat(asked.text()).isEqualTo("{\"expiresIn\":300,\"resendAfter\":30}");
        }
        Account real = api.rider();
        redis.delete("dev:sms:" + real.phone());
        api.post("/api/v1/auth/password/forgot", null, Map.of("phone", real.phone()));
        api.smsCode(real.phone());   // later in the queue than the others, and already here
        for (String phone : List.of(stranger, blocked.phone(), admin.phone())) {
            assertThat(redis.hasKey("dev:sms:" + phone)).as("nothing was sent to " + phone).isFalse();
        }
        assertThat(api.post("/api/v1/auth/password/forgot", null, Map.of("phone", "+447700900123")).code()).isEqualTo("UNSUPPORTED_NUMBER");
    }

    // --- A new e-mail address -------------------------------------------------------------------

    @Test
    void aNewAddressNeedsThePasswordAndItsOwnCode() {
        Account rider = api.rider();
        String first = "it-" + UUID.randomUUID() + "@example.com";
        String second = "it-" + UUID.randomUUID() + "@example.com";
        assertThat(setEmail(rider, "a guess", first, proof(first)).code()).isEqualTo("WRONG_PASSWORD");
        assertThat(setEmail(rider, PASSWORD, first, "made up").code()).isEqualTo("EMAIL_NOT_VERIFIED");
        redis.delete(redis.keys("otp:*"));
        Answer set = setEmail(rider, PASSWORD, first, proof(first));
        assertThat(set.status()).as(set.text()).isEqualTo(200);
        assertThat(set.body().path("email").asString()).isEqualTo("i•••@example.com");
        assertThat(me(rider.token())).as("this is no reason to log anybody out").isEqualTo(200);

        assertThat(setEmail(rider, PASSWORD, second, proof(second)).status()).isEqualTo(200);
        Road.await("the notice", () -> MAILPIT.mailTo(first).subject().equals("Your e-mail address was changed"));
        assertThat(MAILPIT.mailTo(second).subject()).as("the notice goes to the old address, not to the new one").isEqualTo("Your verification code");

        Account other = api.rider();
        redis.delete(redis.keys("otp:*"));
        assertThat(setEmail(other, PASSWORD, second, proof(second)).code()).isEqualTo("EMAIL_ALREADY_USED");
        assertThat(jdbc.queryForMap("SELECT email_hash, email_encrypted FROM users WHERE id = ?", rider.id()).get("email_hash").toString())
                .matches("[0-9a-f]{64}");
    }

    private Answer setEmail(Account who, String password, String email, String token) {
        return api.post("/api/v1/me/email", who.token(), Map.of("password", password, "email", email, "verificationToken", token));
    }

    private String proof(String mailbox) {
        int before = MAILPIT.mailsTo(mailbox);
        assertThat(api.post("/api/v1/auth/otp/request", null, Map.of("email", mailbox)).status()).isEqualTo(202);
        Road.await("a mail", () -> MAILPIT.mailsTo(mailbox) > before);
        return api.post("/api/v1/auth/otp/verify", null, Map.of("email", mailbox, "code", MAILPIT.codeFor(mailbox))).body()
                .path("verificationToken").asString();
    }

    // --- Leaving ------------------------------------------------------------------------------

    @Test
    void aDeletedAccountLeavesNothingAboutThePerson() {
        Account rider = api.rider();
        assertThat(api.get("/api/v1/users/" + rider.id(), rider.token()).body().path("displayName").asString()).isEqualTo("Ravi");
        String oldHash = jdbc.queryForObject("SELECT phone_hash FROM users WHERE id = ?", String.class, rider.id());
        redis.delete("dev:sms:" + rider.phone());
        assertThat(api.post("/api/v1/me/deletion", rider.token(), Map.of("password", PASSWORD)).status()).isEqualTo(204);

        assertThat(me(rider.token())).isEqualTo(401);
        assertThat(login(rider.phone(), PASSWORD).status()).isEqualTo(401);
        assertThat(api.sms(rider.phone())).startsWith("Your account was deleted");
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM users WHERE id = ?", rider.id());
        assertThat(row.get("full_name")).isEqualTo("Deleted user");
        assertThat(row.get("phone_hash")).isNotEqualTo(oldHash);
        assertThat((byte[]) row.get("phone_encrypted")).containsOnly(0);
        assertThat(row.get("password_hash")).isEqualTo("deleted");
        Account other = api.rider();
        assertThat(api.get("/api/v1/users/" + rider.id(), other.token()).status()).as("not in the cache either").isEqualTo(404);
        assertThat(api.post("/api/v1/auth/register", null, Map.of("phone", rider.phone(), "fullName", "Ravi", "password", PASSWORD, "cityId", "BLR",
                "verificationToken", api.verifiedPhone(rider.phone()))).status()).as("the number is free again").isEqualTo(201);
    }

    @Test
    void nobodyLeavesInTheMiddleOfATrip() {
        UUID driver = road.driver(VehicleTier.MINI, Road.PICKUP);
        Account rider = api.rider();
        GATEWAY.onOffer = offer -> { };
        var trip = road.book(rider.id());
        assertThat(api.post("/api/v1/me/deletion", rider.token(), Map.of("password", PASSWORD)).code()).isEqualTo("TRIP_NOT_OVER");
        assertThat(me(rider.token())).as("nothing has changed").isEqualTo(200);
        jdbc.update("DELETE FROM active_trips WHERE trip_id = ?", trip.tripId());
        assertThat(api.post("/api/v1/me/deletion", rider.token(), Map.of("password", PASSWORD)).status()).isEqualTo(204);
        assertThat(driver).isNotNull();
    }

    /** The two lock the same row: either the booking comes first and the account stays, or it finds no account. */
    @Test
    void aBookingAndADeletionAtTheSameMoment() throws Exception {
        for (int i = 0; i < 8; i++) {
            Account rider = api.rider();
            String quote = road.quote(rider.id());
            Answer deleted;
            Answer booked;
            try (ExecutorService phones = Executors.newVirtualThreadPerTaskExecutor()) {
                var deletion = phones.submit(() -> api.post("/api/v1/me/deletion", rider.token(), Map.of("password", PASSWORD)));
                Road.pause(20 + 8L * i);   // the password check takes about 50 ms
                var booking = phones.submit(() -> api.post("/api/v1/trips", rider.token(),
                        Map.of("quoteToken", quote, "vehicleTier", "MINI"), Map.of("Idempotency-Key", Road.key())));
                deleted = deletion.get();
                booked = booking.get();
            }
            boolean gone = deleted.status() == 204;
            boolean trip = booked.status() == 201 || booked.status() == 202 || booked.status() == 200;
            assertThat(gone).as("deletion " + deleted.text() + ", booking " + booked.text()).isNotEqualTo(trip);
        }
    }

    @Test
    void aDriversCarAndLicenceAreFreeAfterwardsButNotThoseOfASuspendedOne() {
        String plate = newPlate();
        String license = newLicense();
        String phone = newPhone();
        Answer signUp = api.registerDriver(phone, plate, license);
        UUID id = UUID.fromString(signUp.body().path("userId").asString());
        jdbc.update("UPDATE drivers SET kyc_status = 'APPROVED', current_status = 'AVAILABLE' WHERE driver_id = ?", id);
        assertThat(api.post("/api/v1/me/deletion", access(signUp), Map.of("password", PASSWORD)).status()).isEqualTo(204);
        assertThat(jdbc.queryForMap("SELECT current_status, kyc_status, vehicle_plate, vehicle_model FROM drivers WHERE driver_id = ?", id))
                .containsEntry("current_status", "OFFLINE").containsEntry("kyc_status", "REJECTED").containsEntry("vehicle_plate", "DELETED")
                .containsEntry("vehicle_model", "deleted");

        Answer second = api.registerDriver(newPhone(), plate, license);
        assertThat(second.status()).as("free for a new account").isEqualTo(201);
        UUID suspended = UUID.fromString(second.body().path("userId").asString());
        jdbc.update("UPDATE drivers SET kyc_status = 'SUSPENDED', kyc_reason = 'complaints' WHERE driver_id = ?", suspended);
        assertThat(api.post("/api/v1/me/deletion", access(second), Map.of("password", PASSWORD)).status()).isEqualTo(204);
        assertThat(api.registerDriver(newPhone(), plate, newLicense()).code()).as("no way around a suspension with the car").isEqualTo("ALREADY_REGISTERED");
        assertThat(api.registerDriver(newPhone(), newPlate(), license).code()).as("nor with the licence").isEqualTo("ALREADY_REGISTERED");

        Answer third = api.registerDriver(newPhone(), newPlate(), newLicense());
        UUID driving = UUID.fromString(third.body().path("userId").asString());
        jdbc.update("UPDATE drivers SET kyc_status = 'APPROVED', current_status = 'ON_TRIP' WHERE driver_id = ?", driving);
        assertThat(api.post("/api/v1/me/deletion", access(third), Map.of("password", PASSWORD)).code()).isEqualTo("DRIVER_ON_TRIP");
        jdbc.update("UPDATE drivers SET current_status = 'OFFLINE' WHERE driver_id = ?", driving);
    }

    @Test
    void everythingHereNeedsALogin() {
        assertThat(me(null)).isEqualTo(401);
        assertThat(api.delete("/api/v1/me/sessions", null).status()).isEqualTo(401);
        for (String path : List.of("password", "email", "deletion")) {
            assertThat(api.post("/api/v1/me/" + path, null, Map.of()).status()).as(path).isEqualTo(401);
        }
    }
}
