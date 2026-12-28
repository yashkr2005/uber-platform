package com.uber.driver;

import com.uber.auth.crypto.PasswordHasher;
import com.uber.auth.crypto.PhoneNumbers;
import com.uber.common.background.RedisRounds;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Account;
import com.uber.support.TestApi.Answer;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

import static com.uber.support.TestApi.driverSignUp;
import static com.uber.support.TestApi.newLicense;
import static com.uber.support.TestApi.newPhone;
import static com.uber.support.TestApi.newPlate;
import static org.assertj.core.api.Assertions.assertThat;

/** A driver's life from the driver's side: applying, going online and offline, and what the gateway sees of it. */
class DriverApiIT extends IntegrationTest {

    @Autowired
    @AsAdmin
    JdbcTemplate jdbc;
    @Autowired
    DataSource connections;
    @Autowired
    JdbcClient jdbcClient;
    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    @Autowired
    RedisConnectionFactory redisConnections;
    @Autowired
    DriverPresence presence;
    @Autowired
    PhoneNumbers hasher;
    @Autowired
    PasswordHasher passwords;
    @Value("${local.server.port}")
    int port;

    TestApi api;

    @BeforeEach
    void setUp() {
        api = new TestApi(port, redis);
    }

    // --- Applying ------------------------------------------------------------------

    @Test
    void aDriverAppliesAndNothingInTheRequestCanSkipTheReview() {
        String phone = newPhone();
        String license = newLicense();
        Map<String, Object> body = driverSignUp(phone, api.verifiedPhone(phone), "ka-01 zz " + phone.substring(9), license);
        body.putAll(Map.of("role", "ADMIN", "kycStatus", "APPROVED", "currentStatus", "AVAILABLE", "ratingAvg", 1, "totalTrips", 999));
        Answer created = api.post("/api/v1/auth/register/driver", null, body);
        assertThat(created.status()).as(created.text()).isEqualTo(201);
        assertThat(created.body().path("role").asString()).isEqualTo("DRIVER");

        UUID id = UUID.fromString(created.body().path("userId").asString());
        Map<String, Object> row = jdbc.queryForMap("SELECT u.role, d.* FROM drivers d JOIN users u ON u.id = d.driver_id WHERE driver_id = ?", id);
        assertThat(row).containsEntry("role", "DRIVER").containsEntry("kyc_status", "PENDING").containsEntry("current_status", "OFFLINE")
                .containsEntry("total_trips", 0).containsEntry("city_id", "BLR")
                .containsEntry("vehicle_plate", "KA01ZZ" + phone.substring(9));
        assertThat(row.get("license_number_hash")).as("a keyed hash, never the number")
                .isEqualTo(hasher.hash("license:" + license)).isNotEqualTo(hasher.hash(license));

        Answer profile = api.get("/api/v1/driver", created.body().path("accessToken").asString());
        assertThat(profile.status()).isEqualTo(200);
        assertThat(profile.body().path("kycStatus").asString()).isEqualTo("PENDING");
        assertThat(profile.body().path("online").asBoolean()).isFalse();
        assertThat(profile.text()).doesNotContain(license, "icense", phone, "ersion");
    }

    @Test
    void badApplicationsAreRefusedWithoutEchoingTheLicence() {
        String phone = newPhone();
        Map<String, Object> body = driverSignUp(phone, "x", "K!", "KA01-secret-number-that-is-too-long");
        body.put("vehicleTier", "SPACESHIP");
        body.put("vehicleModel", "Swift\nINFO fake log line");
        Answer answer = api.post("/api/v1/auth/register/driver", null, body);
        assertThat(answer.status()).isEqualTo(400);
        assertThat(answer.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(answer.body().path("fields").toString()).contains("vehicleTier", "vehiclePlate", "vehicleModel", "licenseNumber");
        assertThat(answer.text()).doesNotContain("secret-number", "fake log line", "SPACESHIP");

        assertThat(api.registerDriver(phone, newPlate(), newLicense()).status()).as("nothing was used up").isEqualTo(201);
    }

    /** One account per car and per licence, and a refused sign-up leaves nothing behind. */
    @Test
    void aCarOrLicenceThatIsTakenIsRefusedAsAWhole() {
        String plate = newPlate();
        String license = newLicense();
        assertThat(api.registerDriver(newPhone(), plate, license).status()).isEqualTo(201);

        String phone = newPhone();
        Answer samePlate = api.registerDriver(phone, plate.substring(0, 4).toLowerCase() + " - " + plate.substring(4), newLicense());
        assertThat(samePlate.status()).isEqualTo(409);
        assertThat(samePlate.code()).isEqualTo("ALREADY_REGISTERED");
        Answer sameLicense = api.registerDriver(phone, newPlate(), license.substring(0, 4) + " " + license.substring(4));
        assertThat(sameLicense.code()).as("the same answer: it does not tell which of the two exists").isEqualTo("ALREADY_REGISTERED");
        assertThat(sameLicense.body().path("detail")).isEqualTo(samePlate.body().path("detail"));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE phone_hash = ?", Integer.class, hasher.hash(phone)))
                .as("no account without a driver profile").isZero();
        assertThat(api.registerDriver(phone, newPlate(), newLicense()).status()).isEqualTo(201);
    }

    @Test
    void anApplicationCanBeCorrectedOnlyWhileNobodyReviewsIt() {
        Account driver = api.driver();
        Map<String, Object> corrected = Map.of("vehicleTier", "XL", "vehiclePlate", newPlate(), "vehicleModel", "Innova", "licenseNumber", newLicense());
        Answer waiting = api.put("/api/v1/driver/application", driver.token(), corrected);
        assertThat(waiting.status()).as(waiting.text()).isEqualTo(200);
        assertThat(waiting.body().path("vehicleTier").asString()).isEqualTo("XL");

        jdbc.update("UPDATE drivers SET kyc_status = 'REJECTED', kyc_reason = 'blurred photo' WHERE driver_id = ?", driver.id());
        assertThat(api.get("/api/v1/driver", driver.token()).body().path("kycReason").asString()).isEqualTo("blurred photo");
        Answer refused = api.put("/api/v1/driver/application", driver.token(), corrected);
        assertThat(refused.body().path("kycStatus").asString()).as("back in the queue").isEqualTo("PENDING");
        assertThat(refused.body().path("kycReason").isNull()).isTrue();

        // A new car: the rider reads the plate before getting in, so it has to be the right one, and somebody has to have looked at it.
        jdbc.update("UPDATE drivers SET kyc_status = 'APPROVED', current_status = 'AVAILABLE' WHERE driver_id = ?", driver.id());
        assertThat(api.put("/api/v1/driver/application", driver.token(), corrected).code()).as("on the road").isEqualTo("APPLICATION_NOT_EDITABLE");
        jdbc.update("UPDATE drivers SET current_status = 'OFFLINE' WHERE driver_id = ?", driver.id());
        String plate = newPlate();
        Answer newCar = api.put("/api/v1/driver/application", driver.token(), Map.of("vehicleTier", "XL", "vehiclePlate", plate, "vehicleModel", "Innova", "licenseNumber", newLicense()));
        assertThat(newCar.body().path("kycStatus").asString()).as(newCar.text()).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT vehicle_plate FROM drivers WHERE driver_id = ?", String.class, driver.id())).isEqualTo(plate);
        assertThat(api.put("/api/v1/driver/availability", driver.token(), Map.of("online", true)).status()).as("no rides before the review").isEqualTo(403);

        for (String status : List.of("UNDER_REVIEW", "SUSPENDED")) {
            jdbc.update("UPDATE drivers SET kyc_status = ?, kyc_reason = ? WHERE driver_id = ?", status,
                    status.equals("SUSPENDED") ? "complaints" : null, driver.id());
            assertThat(api.put("/api/v1/driver/application", driver.token(), corrected).code()).as(status).isEqualTo("APPLICATION_NOT_EDITABLE");
        }
    }

    /**
     * Many sign-ups at once: the password queue is full and the app is told to try
     * again. The phone verification must survive that, or "again" would need a new SMS.
     */
    @Test
    void tryAgainReallyWorksAfterABusyMoment() throws Exception {
        String phone = newPhone();
        Map<String, Object> body = driverSignUp(phone, api.verifiedPhone(phone), newPlate(), newLicense());
        Semaphore slots = (Semaphore) ReflectionTestUtils.getField(passwords, "slots");
        int all = slots.drainPermits();
        try {
            Answer busy = api.post("/api/v1/auth/register/driver", null, body);
            assertThat(busy.status()).isEqualTo(503);
            assertThat(busy.code()).isEqualTo("AUTH_BUSY");
        } finally {
            slots.release(all);
        }
        assertThat(api.post("/api/v1/auth/register/driver", null, body).status()).isEqualTo(201);
        assertThat(api.post("/api/v1/auth/register/driver", null, body).code()).as("used up now").isEqualTo("PHONE_NOT_VERIFIED");
    }

    // --- Who may call what ------------------------------------------------------------

    @Test
    void onlyDriversGetToTheDriverApi() {
        Account rider = api.rider();
        for (String token : new String[]{rider.token(), null}) {
            int expected = token == null ? 401 : 403;
            assertThat(api.get("/api/v1/driver", token).status()).isEqualTo(expected);
            assertThat(api.put("/api/v1/driver/availability", token, Map.of("online", true)).status()).isEqualTo(expected);
            assertThat(api.put("/api/v1/driver/application", token, Map.of()).status()).isEqualTo(expected);
        }
    }

    // --- Online and offline -------------------------------------------------------------

    @Test
    void withoutAnApprovalNobodyGoesOnline() {
        Account driver = api.driver();
        for (String status : List.of("PENDING", "UNDER_REVIEW", "REJECTED", "SUSPENDED")) {
            jdbc.update("UPDATE drivers SET kyc_status = ?, kyc_reason = ? WHERE driver_id = ?", status,
                    status.equals("REJECTED") || status.equals("SUSPENDED") ? "a reason" : null, driver.id());
            Answer answer = online(driver, true);
            assertThat(answer.status()).as(status).isEqualTo(403);
            assertThat(answer.code()).isEqualTo("DRIVER_NOT_APPROVED");
            assertThat(redis.hasKey(onlineKey(driver.id()))).isFalse();
        }
        approve(driver);
        jdbc.update("UPDATE users SET is_active = false WHERE id = ?", driver.id());
        assertThat(online(driver, true).code()).as("a disabled account, with a token that is still valid").isEqualTo("DRIVER_NOT_APPROVED");
    }

    @Test
    void onlineTellsTheGatewayAndOfflineTakesTheDriverOffTheMap() {
        Account driver = approve(api.driver());
        Answer first = online(driver, true);
        assertThat(first.status()).as(first.text()).isEqualTo(200);
        assertThat(first.body().path("online").asBoolean()).isTrue();
        assertThat(redis.opsForValue().get(onlineKey(driver.id()))).isEqualTo("MINI");
        assertThat(redis.getExpire(onlineKey(driver.id()))).isBetween(290L, 300L);
        long version = version(driver);
        assertThat(online(driver, true).status()).as("the same tap twice").isEqualTo(200);
        assertThat(version(driver)).isEqualTo(version);

        onTheMap(driver.id(), "8860145b49fffff");   // as the gateway writes it
        redis.opsForZSet().add("h3:drivers:{BLR}:8860145b49fffff", "somebody-else", 1);
        assertThat(online(driver, false).body().path("online").asBoolean()).isFalse();
        assertThat(redis.hasKey(onlineKey(driver.id()))).isFalse();
        assertThat(redis.hasKey("driver:loc:{BLR}:" + driver.id())).isFalse();
        assertThat(redis.opsForZSet().range("h3:drivers:{BLR}:8860145b49fffff", 0, -1)).contains("somebody-else")
                .doesNotContain(driver.id().toString());
        assertThat(redis.hasKey("driver:last:{BLR}:" + driver.id())).as("off and on is no way around the speed check").isTrue();
        assertThat(online(driver, false).status()).isEqualTo(200);
    }

    @Test
    void nobodyGoesOfflineWithARiderInTheCar() {
        Account driver = approve(api.driver());
        online(driver, true);
        jdbc.update("UPDATE drivers SET current_status = 'ON_TRIP', version = version + 1 WHERE driver_id = ?", driver.id());
        Answer answer = online(driver, false);
        assertThat(answer.status()).isEqualTo(409);
        assertThat(answer.code()).isEqualTo("DRIVER_ON_TRIP");
        assertThat(redis.hasKey(onlineKey(driver.id()))).isTrue();
        assertThat(online(driver, true).body().path("onTrip").asBoolean()).as("\"online\" does not end the trip").isTrue();
    }

    /** 40 taps at once: whatever the last one was, Redis says the same as the database. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void theCopyInRedisIsRightAfterManyTapsAtOnce(CapturedOutput log) throws Exception {
        int skipped = 0;
        for (int round = 0; round < 5 + skipped; round++) {
            Account driver = approve(api.driver());
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<Answer>> taps = new ArrayList<>();
                for (int i = 0; i < 40; i++) {
                    boolean on = i % 2 == 0;
                    taps.add(pool.submit(() -> tap(driver, on)));
                }
                for (Future<Answer> tap : taps) {
                    assertThat(tap.get().status()).isEqualTo(200);
                }
            }
            awaitRedis();
            if (log.getAll().lines().anyMatch(l -> l.contains("driver_presence_not_written") && l.contains(driver.id().toString()))) {
                assertThat(++skipped).as("rounds in which Redis was too slow on this computer").isLessThan(10);
                continue;   // the app left the repair to the renewal: such a round says nothing about the order
            }
            boolean online = !"OFFLINE".equals(status(driver));
            assertThat(redis.hasKey(onlineKey(driver.id()))).as("database: online=" + online).isEqualTo(online);
        }
    }

    /**
     * The unlucky moment, on purpose: a driver goes online, and is suspended after
     * the row was read but before the key is written. The key must not stay.
     */
    @Test
    void aSuspensionWhileTheKeyIsWrittenWins() {
        Account driver = approve(api.driver());
        jdbc.update("UPDATE drivers SET current_status = 'AVAILABLE', version = version + 1 WHERE driver_id = ?", driver.id());
        withHook(new StringRedisTemplate(redisConnections) {
            boolean done;

            @Override
            public ValueOperations<String, String> opsForValue() {
                if (!done) {
                    done = true;
                    suspend(driver);
                }
                return super.opsForValue();
            }
        }).sync(driver.id());
        assertThat(redis.hasKey(onlineKey(driver.id()))).isFalse();
    }

    // --- The renewal every minute ---------------------------------------------------------

    @Test
    void theRenewalBringsEverybodyBackAfterRedisForgotThem() throws Exception {
        int many = 1_200;   // more than two pages
        String city = "T" + UUID.randomUUID().toString().substring(0, 8).toUpperCase().replace('-', 'X');
        jdbc.update("""
                WITH u AS (INSERT INTO users (role, phone_hash, phone_encrypted, full_name, password_hash, city_id)
                    SELECT 'DRIVER', encode(sha256((? || i)::bytea), 'hex'), decode(repeat('ab', 40), 'hex'), 'D', 'h', ?
                    FROM generate_series(1, ?) i RETURNING id)
                INSERT INTO drivers (driver_id, city_id, vehicle_tier, vehicle_plate, vehicle_model, license_number_hash, kyc_status, current_status)
                SELECT id, ?, 'AUTO', upper(right(replace(id::text, '-', ''), 15)), 'Bajaj', encode(sha256(id::text::bytea), 'hex'), 'APPROVED',
                       CASE WHEN row_number() OVER () % 3 = 0 THEN 'ON_TRIP' ELSE 'AVAILABLE' END
                FROM u""", city, city, many, city);
        try {
            assertThat(redis.keys("driver:online:{" + city + "}:*")).isEmpty();
            assertThat(renew()).isGreaterThanOrEqualTo(many);
            assertThat(redis.keys("driver:online:{" + city + "}:*")).hasSize(many);
        } finally {
            jdbc.update("UPDATE drivers SET current_status = 'OFFLINE' WHERE city_id = ?", city);
        }
    }

    /** The same unlucky moment for the renewal: the page was read, then the driver is suspended. */
    @Test
    void theRenewalDoesNotBringASuspendedDriverBack() {
        Account driver = approve(api.driver());
        Account other = approve(api.driver());
        online(driver, true);
        online(other, true);
        withHook(new StringRedisTemplate(redisConnections) {
            @Override
            public List<Object> executePipelined(RedisCallback<?> action) {
                suspend(driver);
                redis.delete(onlineKey(driver.id()));
                return super.executePipelined(action);
            }
        }).renew();
        assertThat(redis.hasKey(onlineKey(driver.id()))).isFalse();
        assertThat(redis.hasKey(onlineKey(other.id()))).isTrue();
    }

    /** And when the ride ends in that moment. The driver would look busy to every search for a minute, although free. */
    @Test
    void theRenewalDoesNotMakeAFreeDriverBusyAgain() {
        Account driver = approve(api.driver());
        online(driver, true);
        String free = redis.opsForValue().get(onlineKey(driver.id()));
        jdbc.update("UPDATE drivers SET current_status = 'ON_TRIP', version = version + 1 WHERE driver_id = ?", driver.id());
        presence.sync(driver.id());
        assertThat(redis.opsForValue().get(onlineKey(driver.id()))).isEqualTo("BUSY");
        withHook(new StringRedisTemplate(redisConnections) {
            @Override
            public List<Object> executePipelined(RedisCallback<?> action) {
                jdbc.update("UPDATE drivers SET current_status = 'AVAILABLE', version = version + 1 WHERE driver_id = ?", driver.id());
                presence.sync(driver.id());
                return super.executePipelined(action);
            }
        }).renew();
        assertThat(redis.opsForValue().get(onlineKey(driver.id()))).isEqualTo(free);
    }

    /** Frozen, not stopped: nobody refuses the connection, every packet just disappears. */
    @Test
    void aFrozenDatabaseIsA503BeforeEnvoyGivesUp() throws Exception {
        Account driver = api.driver();
        HikariDataSource pool = connections.unwrap(HikariDataSource.class);
        assertThat(pool.getConnectionTimeout() + pool.getValidationTimeout()).as("the last try can start just before the time is over").isLessThan(2_450);
        api.get("/api/v1/driver", driver.token());   // so that the pool has a connection that has worked a moment ago
        POSTGRES.getDockerClient().pauseContainerCmd(POSTGRES.getContainerId()).exec();
        try {
            for (int i = 0; i < 3; i++) {
                long started = System.nanoTime();
                Answer answer = api.get("/api/v1/driver", driver.token());
                assertThat(answer.status()).as(answer.text()).isEqualTo(503);
                assertThat(answer.code()).isEqualTo("DEPENDENCY_UNAVAILABLE");
                // Without the limits it would be 5 or 10 s. Not 2,450: a busy computer needs a second of its own.
                assertThat((System.nanoTime() - started) / 1_000_000).as("request " + i).isLessThan(4_000);
            }
        } finally {
            POSTGRES.getDockerClient().unpauseContainerCmd(POSTGRES.getContainerId()).exec();
        }
        Instant deadline = Instant.now().plusSeconds(30);
        while (api.get("/api/v1/driver", driver.token()).status() != 200) {
            assertThat(Instant.now()).as("works again by itself").isBefore(deadline);
            Thread.sleep(200);
        }
    }

    /** Redis is frozen: the shift starts anyway (the database has it), and the next renewal tells the gateway. */
    @Test
    void redisDownDoesNotStopTheShift() throws Exception {
        Account driver = approve(api.driver());
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            long started = System.nanoTime();
            Answer answer = online(driver, true);
            assertThat(answer.status()).as(answer.text()).isEqualTo(200);
            assertThat((System.nanoTime() - started) / 1_000_000).as("ms; Envoy waits 2,500").isLessThan(1_500);
            presence.renewAll();   // must not throw either
        } finally {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        awaitRedis();
        redis.delete(onlineKey(driver.id()));   // the frozen Redis may still have run the command
        renew();
        assertThat(redis.hasKey(onlineKey(driver.id()))).isTrue();
    }

    // --- helpers ---------------------------------------------------------------------------

    private DriverPresence withHook(StringRedisTemplate template) {
        return new DriverPresence(jdbcClient, template, new RedisRounds(template), new SimpleMeterRegistry());
    }

    /** Like the job, which runs every minute: again if Redis did not answer in time or its breaker is open. */
    private int renew() throws InterruptedException {
        for (Instant deadline = Instant.now().plus(Duration.ofSeconds(10)); ; Thread.sleep(200)) {
            try {
                return presence.renew();
            } catch (DataAccessException e) {
                assertThat(Instant.now()).isBefore(deadline);
            }
        }
    }

    private Answer online(Account driver, boolean online) {
        return api.put("/api/v1/driver/availability", driver.token(), Map.of("online", online));
    }

    /** As a phone does it: a tap that a busy pod has refused (RequestLimit) comes again. */
    private Answer tap(Account driver, boolean online) throws InterruptedException {
        Answer answer = online(driver, online);
        for (int i = 0; i < 20 && answer.status() == 503 && "OVERLOADED".equals(answer.code()); i++) {
            Thread.sleep(200);
            answer = online(driver, online);
        }
        return answer;
    }

    private Account approve(Account driver) {
        jdbc.update("UPDATE drivers SET kyc_status = 'APPROVED', kyc_reason = NULL, version = version + 1 WHERE driver_id = ?", driver.id());
        return driver;
    }

    private void suspend(Account driver) {
        jdbc.update("UPDATE drivers SET kyc_status = 'SUSPENDED', kyc_reason = 'test', current_status = 'OFFLINE', version = version + 1 "
                + "WHERE driver_id = ? AND kyc_status = 'APPROVED'", driver.id());
    }

    private void onTheMap(UUID id, String cell) {
        redis.opsForHash().putAll("driver:loc:{BLR}:" + id, Map.of("lat", "12.97", "lng", "77.59", "h3", cell));
        redis.opsForZSet().add("h3:drivers:{BLR}:" + cell, id.toString(), 9e15);
        redis.opsForValue().set("driver:last:{BLR}:" + id, "12.97 77.59 " + cell + " 100 1");
    }

    private String status(Account driver) {
        return jdbc.queryForObject("SELECT current_status FROM drivers WHERE driver_id = ?", String.class, driver.id());
    }

    private long version(Account driver) {
        return jdbc.queryForObject("SELECT version FROM drivers WHERE driver_id = ?", Long.class, driver.id());
    }

    private static String onlineKey(UUID id) {
        return "driver:online:{BLR}:" + id;
    }
}
