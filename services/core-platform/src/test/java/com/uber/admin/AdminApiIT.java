package com.uber.admin;

import com.uber.common.web.ApiException;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Account;
import com.uber.support.TestApi.Answer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.uber.support.TestApi.newLicense;
import static com.uber.support.TestApi.newPhone;
import static com.uber.support.TestApi.newPlate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What ops can do with drivers, who counts as ops, and the trace every decision leaves. */
@ExtendWith(OutputCaptureExtension.class)
class AdminApiIT extends IntegrationTest {

    private static final String ADMIN_PASSWORD = "a long admin password";

    @Autowired
    Road road;
    @Autowired
    @AsAdmin
    JdbcTemplate jdbc;
    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    @Autowired
    AdminAccounts admins;
    @Autowired
    AuditLog audit;
    @Autowired
    ApplicationContext context;
    @Value("${local.server.port}")
    int port;

    TestApi api;

    @BeforeEach
    void setUp() {
        api = new TestApi(port, redis);
    }

    /** The whole way: applied, reviewed, approved, online, suspended, back. */
    @Test
    void fromTheApplicationToTheRoadAndOffAgain(CapturedOutput output) {
        Account admin = admin();
        String license = newLicense();
        String phone = newPhone();
        Answer signUp = api.registerDriver(phone, newPlate(), license);
        Account driver = new Account(UUID.fromString(signUp.body().path("userId").asString()), phone, signUp.body().path("accessToken").asString());

        assertThat(decide(admin, driver, "APPROVE", Map.of("licenseNumber", license)).code()).as("not without a review").isEqualTo("INVALID_TRANSITION");
        assertThat(decide(admin, driver, "START_REVIEW", Map.of()).status()).isEqualTo(200);
        assertThat(decide(admin, driver, "APPROVE", Map.of()).code()).isEqualTo("LICENSE_NUMBER_REQUIRED");
        assertThat(decide(admin, driver, "APPROVE", Map.of("licenseNumber", newLicense())).code()).isEqualTo("LICENSE_MISMATCH");
        Answer approved = decide(admin, driver, "APPROVE", Map.of("licenseNumber", license.substring(0, 4).toLowerCase() + " " + license.substring(4)));
        assertThat(approved.status()).as(approved.text()).isEqualTo(200);
        assertThat(approved.body().path("driver").path("kycStatus").asString()).isEqualTo("APPROVED");

        assertThat(online(driver).status()).isEqualTo(200);
        redis.opsForHash().put("driver:loc:{BLR}:" + driver.id(), "h3", "8860145b49fffff");
        redis.opsForZSet().add("h3:drivers:{BLR}:8860145b49fffff", driver.id().toString(), 9e15);

        assertThat(decide(admin, driver, "SUSPEND", Map.of("reason", " ")).code()).isEqualTo("REASON_REQUIRED");
        assertThat(decide(admin, driver, "SUSPEND", Map.of("reason", "three complaints about speeding")).status()).isEqualTo(200);
        assertThat(redis.hasKey("driver:online:{BLR}:" + driver.id())).as("off duty for the gateway").isFalse();
        assertThat(redis.hasKey("driver:loc:{BLR}:" + driver.id())).as("off the map").isFalse();
        assertThat(redis.opsForZSet().score("h3:drivers:{BLR}:8860145b49fffff", driver.id().toString())).as("in no hexagon").isNull();
        assertThat(api.get("/api/v1/driver", driver.token()).status()).as("logged out").isEqualTo(401);
        driver = new Account(driver.id(), phone, api.login(phone, TestApi.PASSWORD));
        assertThat(online(driver).code()).as("and cannot come back by themselves").isEqualTo("DRIVER_NOT_APPROVED");
        JsonNode profile = api.get("/api/v1/driver", driver.token()).body();
        assertThat(profile.path("online").asBoolean()).isFalse();
        assertThat(profile.path("kycReason").asString()).as("the driver learns why").isEqualTo("three complaints about speeding");

        assertThat(decide(admin, driver, "REINSTATE", Map.of("reason", "cleared")).status()).isEqualTo(200);
        assertThat(api.get("/api/v1/driver", driver.token()).body().path("online").asBoolean()).as("approved, but the shift starts by hand").isFalse();
        assertThat(online(driver).status()).isEqualTo(200);

        JsonNode history = api.get("/api/v1/admin/drivers/" + driver.id(), admin.token()).body().path("history");
        assertThat(history.valueStream().map(h -> h.path("action").asString())).as("newest first; refused decisions leave nothing")
                .containsExactly("DRIVER_REINSTATE", "DRIVER_SUSPEND", "DRIVER_APPROVE", "DRIVER_START_REVIEW");
        assertThat(history.get(1).path("adminId").asString()).isEqualTo(admin.id().toString());
        assertThat(history.get(1).path("details").toString())
                .isEqualTo("{\"to\":\"SUSPENDED\",\"from\":\"APPROVED\",\"reason\":\"three complaints about speeding\"}");
        assertThat(jdbc.queryForList("SELECT request_id FROM admin_audit_log WHERE target_id = ?", String.class, driver.id()))
                .as("leads to the log lines of the request").doesNotContainNull().hasSize(4);
        assertThat(output.getAll()).contains("driver_kyc_decided", "driver_viewed_by_admin")
                .doesNotContain(license, license.substring(4), phone, ADMIN_PASSWORD, "about speeding");
    }

    /** Every decision from every state: only what the table of DriverReviews.Action allows. */
    @Test
    void decisionsWorkOnlyFromTheRightState() {
        Account admin = admin();
        Map<String, List<String>> allowed = Map.of(
                "START_REVIEW", List.of("PENDING", "REJECTED"),
                "APPROVE", List.of("UNDER_REVIEW"),
                "REJECT", List.of("PENDING", "UNDER_REVIEW"),
                "SUSPEND", List.of("APPROVED"),
                "REINSTATE", List.of("SUSPENDED"));
        String license = newLicense();
        Account driver = driver(license);
        allowed.forEach((action, from) -> {
            for (String status : List.of("PENDING", "UNDER_REVIEW", "APPROVED", "REJECTED", "SUSPENDED")) {
                setStatus(driver, status);
                Answer answer = decide(admin, driver, action, Map.of("reason", "a reason", "licenseNumber", license));
                assertThat(answer.status()).as(action + " from " + status + ": " + answer.text()).isEqualTo(from.contains(status) ? 200 : 409);
            }
        });
    }

    /** Two admins decide at the same moment: one wins, the other is told to look again. One decision, one trace. */
    @Test
    void ofTwoDecisionsAtOnceOneWins() throws Exception {
        Account first = admin();
        Account second = admin();
        for (int round = 0; round < 5; round++) {
            String license = newLicense();
            Account driver = driver(license);
            setStatus(driver, "UNDER_REVIEW");
            long version = version(driver);
            List<Answer> answers = new ArrayList<>();
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<Answer>> both = List.of(
                        pool.submit(() -> decide(first, driver, version, "APPROVE", Map.of("licenseNumber", license))),
                        pool.submit(() -> decide(second, driver, version, "REJECT", Map.of("reason", "expired"))));
                for (Future<Answer> f : both) {
                    answers.add(f.get());
                }
            }
            assertThat(answers).extracting(Answer::status).containsExactlyInAnyOrder(200, 409);
            assertThat(answers).extracting(Answer::code).contains("DRIVER_CHANGED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_audit_log WHERE target_id = ?", Integer.class, driver.id())).isEqualTo(1);
        }
    }

    @Test
    void aDriverWithARiderInTheCarIsNotSuspended() {
        Account driver = driver(newLicense());
        jdbc.update("UPDATE drivers SET kyc_status = 'APPROVED', current_status = 'ON_TRIP' WHERE driver_id = ?", driver.id());
        assertThat(decide(admin(), driver, "SUSPEND", Map.of("reason", "x")).code()).isEqualTo("DRIVER_ON_TRIP");
    }

    @Test
    void aRefusedApplicationCannotTakeACarBackThatBelongsToSomebodyElseByNow() {
        String plate = newPlate();
        Answer stranger = api.registerDriver(newPhone(), plate, newLicense());
        Account fraud = new Account(UUID.fromString(stranger.body().path("userId").asString()), "", "");
        Account admin = admin();
        assertThat(decide(admin, fraud, "REJECT", Map.of("reason", "not your car")).status()).isEqualTo(200);
        assertThat(api.registerDriver(newPhone(), plate, newLicense()).status()).as("the real owner").isEqualTo(201);
        assertThat(decide(admin, fraud, "START_REVIEW", Map.of()).code()).isEqualTo("ALREADY_REGISTERED");
    }

    @Test
    void theQueueComesInPagesOldestFirst() {
        Account admin = admin();
        String city = "Q" + UUID.randomUUID().toString().substring(0, 8).toUpperCase().replace('-', 'X');
        List<String> applied = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Account driver = driver(newLicense());
            jdbc.update("UPDATE drivers SET city_id = ? WHERE driver_id = ?", city, driver.id());
            applied.add(driver.id().toString());
        }
        List<String> seen = new ArrayList<>();
        String after = "";
        int pages = 0;
        do {
            JsonNode page = api.get("/api/v1/admin/drivers?city=" + city + "&limit=2" + after, admin.token()).body();
            page.path("drivers").forEach(d -> seen.add(d.path("driverId").asString()));
            after = page.path("next").isNull() ? null : "&after=" + page.path("next").asString();
            pages++;
        } while (after != null);
        assertThat(seen).containsExactlyElementsOf(applied);
        assertThat(pages).isEqualTo(3);
        for (String bad : List.of("city=blr%27--", "city=BLR&limit=101", "city=BLR&limit=0", "city=BLR&status=ALL", "city=BLR&after=1", "limit=5")) {
            assertThat(api.get("/api/v1/admin/drivers?" + bad, admin.token()).status()).as(bad).isEqualTo(400);
        }
    }

    // --- Who is an admin -----------------------------------------------------------------

    @Test
    void ridersDriversAndStrangersGetNowhere() {
        Account driver = driver(newLicense());
        Map<String, String> tokens = new HashMap<>(Map.of("rider", api.rider().token(), "driver", driver.token()));
        tokens.put("nobody", null);
        tokens.forEach((who, token) -> {
            int expected = token == null ? 401 : 403;
            assertThat(api.get("/api/v1/admin/drivers?city=BLR", token).status()).as(who).isEqualTo(expected);
            assertThat(api.get("/api/v1/admin/drivers/" + driver.id(), token).status()).as(who).isEqualTo(expected);
            assertThat(api.post("/api/v1/admin/drivers/" + driver.id() + "/decisions", token,
                    Map.of("action", "REJECT", "version", 0, "reason", "x")).status()).as(who).isEqualTo(expected);
            assertThat(api.get("/api/v1/admin/no-such-thing", token).status()).as(who).isEqualTo(expected);
        });
        assertThat(api.get("/api/v1/driver", admin().token()).status()).as("and an admin is no driver").isEqualTo(403);
    }

    /** The token of a dismissed admin is valid for up to 15 more minutes; it must be worth nothing at once. */
    @Test
    void aDisabledAdminIsOutAtOnce() {
        Account admin = admin();
        assertThat(api.get("/api/v1/admin/drivers?city=BLR", admin.token()).status()).isEqualTo(200);
        jdbc.update("UPDATE users SET is_active = false WHERE id = ?", admin.id());
        Answer answer = api.get("/api/v1/admin/drivers?city=BLR", admin.token());
        assertThat(answer.status()).isEqualTo(403);
        assertThat(answer.code()).isEqualTo("FORBIDDEN");
    }

    // --- The second factor --------------------------------------------------------------------

    @Test
    void anAdminsPasswordAloneOpensNothing() {
        String phone = newPhone();
        String mailbox = "ops-" + UUID.randomUUID() + "@example.com";
        UUID id = admins.create(phone, mailbox, "Ops", ADMIN_PASSWORD, "BLR");
        long minute = Instant.now().getEpochSecond() / 60;   // bots have used up the codes of this minute
        List<String> budget = List.of("otp:budget:" + minute, "otp:budget:" + (minute + 1));
        budget.forEach(key -> redis.opsForValue().set(key, "300", Duration.ofMinutes(2)));
        Answer first = api.post("/api/v1/auth/login", null, Map.of("phone", phone, "password", ADMIN_PASSWORD));
        redis.delete(budget);
        assertThat(first.status()).as("the admins can still get in").isEqualTo(202);
        assertThat(first.body().path("accessToken").isMissingNode()).isTrue();
        String challenge = first.body().path("challengeToken").asString();
        String code = api.smsCode(phone);
        assertThat(MAILPIT.codeFor(mailbox)).as("the same code on both ways").isEqualTo(code);
        assertThat(MAILPIT.mailTo(mailbox).text()).contains("If that was not you, change it now.");

        String wrong = code.equals("000000") ? "111111" : "000000";
        assertThat(code(challenge, wrong).code()).isEqualTo("INVALID_CODE");
        assertThat(code("a-made-up-challenge", code).code()).as("a code without the password").isEqualTo("LOGIN_EXPIRED");
        Answer done = code(challenge, code);
        assertThat(done.status()).as(done.text()).isEqualTo(200);
        assertThat(api.get("/api/v1/admin/drivers?city=BLR", done.body().path("accessToken").asString()).status()).isEqualTo(200);
        assertThat(code(challenge, code).code()).as("both work once").isEqualTo("LOGIN_EXPIRED");
        assertThat(api.get("/api/v1/me", done.body().path("accessToken").asString()).body().path("userId").asString()).isEqualTo(id.toString());
    }

    @Test
    void aCodeIsWorthNothingAfterThePasswordWasChanged() {
        String phone = newPhone();
        admins.create(phone, null, "Ops", ADMIN_PASSWORD, "BLR");
        Answer thief = api.post("/api/v1/auth/login", null, Map.of("phone", phone, "password", ADMIN_PASSWORD));
        String code = api.smsCode(phone);
        assertThatThrownBy(() -> admins.resetPassword(phone, "elevenchars")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> admins.resetPassword(newPhone(), ADMIN_PASSWORD)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> admins.resetPassword(api.rider().phone(), ADMIN_PASSWORD)).as("only for admins").isInstanceOf(IllegalArgumentException.class);
        UUID id = admins.resetPassword(phone, "a completely new passphrase");
        assertThat(code(thief.body().path("challengeToken").asString(), code).code()).isEqualTo("LOGIN_EXPIRED");
        assertThat(jdbc.queryForList("SELECT action FROM admin_audit_log WHERE target_id = ? ORDER BY audit_id", String.class, id))
                .containsExactly("ADMIN_CREATE", "ADMIN_PASSWORD_RESET");
    }

    /** For riders, an ended login may live on for some minutes while Redis is away. For admins it may not. */
    @Test
    void anEndedAdminLoginIsOutEvenWhenRedisHasForgottenIt() {
        Account admin = admin();
        assertThat(api.get("/api/v1/admin/drivers?city=BLR", admin.token()).status()).isEqualTo(200);
        assertThat(api.delete("/api/v1/me/sessions", admin.token()).status()).isEqualTo(204);
        redis.delete("auth:gen:{" + admin.id() + "}");
        assertThat(api.get("/api/v1/admin/drivers?city=BLR", admin.token()).status()).isIn(401, 403);
    }

    private Answer code(String challenge, String code) {
        return api.post("/api/v1/auth/login/code", null, Map.of("challengeToken", challenge, "code", code));
    }

    // --- Ending somebody's access --------------------------------------------------------------

    @Test
    void aSuspendedDriverIsLoggedOutAtOnceAndMayStillReadWhy() {
        String phone = newPhone();
        Answer signUp = api.registerDriver(phone, newPlate(), newLicense());
        Account driver = new Account(UUID.fromString(signUp.body().path("userId").asString()), phone, signUp.body().path("accessToken").asString());
        jdbc.update("UPDATE drivers SET kyc_status = 'APPROVED' WHERE driver_id = ?", driver.id());
        redis.opsForValue().set("ws:conn:{" + driver.id() + "}", GATEWAY.address() + " c1 1");
        GATEWAY.endedSessions.clear();
        assertThat(decide(admin(), driver, "SUSPEND", Map.of("reason", "complaints")).status()).isEqualTo(200);

        assertThat(api.get("/api/v1/driver", driver.token()).status()).as("a token with 15 minutes left").isEqualTo(401);
        assertThat(GATEWAY.endedSessions).singleElement().satisfies(call -> assertThat(call.getUserId()).isEqualTo(driver.id().toString()));
        redis.delete("ws:conn:{" + driver.id() + "}");
        String again = api.login(phone, TestApi.PASSWORD);
        assertThat(api.get("/api/v1/driver", again).body().path("kycReason").asString()).isEqualTo("complaints");
        assertThat(online(new Account(driver.id(), phone, again)).code()).isEqualTo("DRIVER_NOT_APPROVED");
    }

    @Test
    void aBlockedRiderIsOutUntilSomebodyLetsThemInAgain() {
        Account admin = admin();
        Account rider = api.rider();
        Answer found = api.post("/api/v1/admin/users/search", admin.token(), Map.of("phone", rider.phone()));
        assertThat(found.body().path("userId").asString()).isEqualTo(rider.id().toString());
        assertThat(found.text()).as("ops does not need the number to decide").doesNotContain(rider.phone().substring(3));

        assertThat(act(admin, rider, "block", " ").code()).as("a reason is needed").isEqualTo("VALIDATION_FAILED");
        Answer blocked = act(admin, rider, "block", "threatened a driver");
        assertThat(blocked.body().path("active").asBoolean()).isFalse();
        assertThat(blocked.body().path("history").path(0).path("action").asString()).isEqualTo("USER_BLOCK");
        assertThat(act(admin, rider, "block", "again").body().path("history").size()).as("already blocked: nothing to note").isEqualTo(1);
        assertThat(api.get("/api/v1/me", rider.token()).status()).isEqualTo(401);
        assertThat(api.post("/api/v1/auth/login", null, Map.of("phone", rider.phone(), "password", TestApi.PASSWORD)).code()).isEqualTo("INVALID_CREDENTIALS");

        assertThat(act(admin, rider, "unblock", "it was somebody else").body().path("active").asBoolean()).isTrue();
        assertThat(api.get("/api/v1/me", rider.token()).status()).as("the old logins stay ended").isEqualTo(401);
        assertThat(api.get("/api/v1/me", api.login(rider.phone(), TestApi.PASSWORD)).status()).isEqualTo(200);
    }

    @Test
    void whoIsNotBlocked() {
        Account admin = admin();
        assertThat(act(admin, admin, "block", "x").code()).as("nobody locks themselves out").isEqualTo("OWN_ACCOUNT");
        assertThat(act(admin, driver(newLicense()), "block", "x").code()).isEqualTo("SUSPEND_DRIVERS");
        Account rider = api.rider();
        road.clear(GATEWAY);
        road.book(rider.id());
        assertThat(act(admin, rider, "block", "x").code()).isEqualTo("TRIP_NOT_OVER");
        assertThat(api.get("/api/v1/me", rider.token()).status()).as("nothing has changed").isEqualTo(200);
        road.clear(GATEWAY);
        assertThat(api.post("/api/v1/admin/users/" + UUID.randomUUID() + "/block", admin.token(), Map.of("reason", "x")).code()).isEqualTo("USER_NOT_FOUND");
        assertThat(act(rider, rider, "unblock", "x").status()).as("a rider").isEqualTo(403);
    }

    private Answer act(Account admin, Account user, String action, String reason) {
        return api.post("/api/v1/admin/users/" + user.id() + "/" + action, admin.token(), Map.of("reason", reason));
    }

    @Test
    void adminsAreCreatedOnTheServerOnly() {
        Account rider = api.rider();
        assertThatThrownBy(() -> admins.create(rider.phone(), null, "Ops", ADMIN_PASSWORD, "BLR")).as("an existing account is never promoted")
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("ACCOUNT_ALREADY_EXISTS"));
        assertThat(jdbc.queryForObject("SELECT role FROM users WHERE id = ?", String.class, rider.id())).isEqualTo("RIDER");
        String phone = newPhone();
        assertThatThrownBy(() -> admins.create(phone, null, "Ops", "elevenchars", "BLR")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> admins.create(phone, null, " ", ADMIN_PASSWORD, "BLR")).isInstanceOf(IllegalArgumentException.class);

        UUID id = admins.create(phone, null, "Ops", ADMIN_PASSWORD, "BLR");
        assertThat(jdbc.queryForMap("SELECT admin_id, action FROM admin_audit_log WHERE target_id = ?", id))
                .containsEntry("admin_id", null).containsEntry("action", "ADMIN_CREATE");
        assertThat(context.getBeansOfType(CreateAdminCommand.class)).as("the command is not there in a normal start").isEmpty();
    }

    @Test
    void theAuditLogNeedsTheTransactionOfTheChange() {
        assertThatThrownBy(() -> audit.record(null, "DRIVER_APPROVE", "DRIVER", UUID.randomUUID(), Map.of()))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    // --- helpers ---------------------------------------------------------------------------

    private Account admin() {
        String phone = newPhone();
        UUID id = admins.create(phone, null, "Ops", ADMIN_PASSWORD, "BLR");
        return new Account(id, phone, api.login(phone, ADMIN_PASSWORD));
    }

    private Account driver(String license) {
        Answer signUp = api.registerDriver(newPhone(), newPlate(), license);
        return new Account(UUID.fromString(signUp.body().path("userId").asString()), "", signUp.body().path("accessToken").asString());
    }

    private Answer online(Account driver) {
        return api.put("/api/v1/driver/availability", driver.token(), Map.of("online", true));
    }

    private Answer decide(Account admin, Account driver, String action, Map<String, String> more) {
        return decide(admin, driver, version(driver), action, more);
    }

    private Answer decide(Account admin, Account driver, long version, String action, Map<String, String> more) {
        Map<String, Object> body = new HashMap<>(more);
        body.put("action", action);
        body.put("version", version);
        return api.post("/api/v1/admin/drivers/" + driver.id() + "/decisions", admin.token(), body);
    }

    private void setStatus(Account driver, String status) {
        jdbc.update("UPDATE drivers SET kyc_status = ?, kyc_reason = ?, version = version + 1 WHERE driver_id = ?", status,
                status.equals("REJECTED") || status.equals("SUSPENDED") ? "a reason" : null, driver.id());
    }

    private long version(Account driver) {
        return jdbc.queryForObject("SELECT version FROM drivers WHERE driver_id = ?", Long.class, driver.id());
    }
}
