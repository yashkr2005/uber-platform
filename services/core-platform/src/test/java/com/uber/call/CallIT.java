package com.uber.call;

import com.uber.auth.AuthProperties;
import com.uber.support.AuthPropertiesFixture;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Account;
import com.uber.support.TestApi.Answer;
import com.uber.trip.Trips;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static com.uber.support.Road.is;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Two people who can call each other, and never see each other's number. */
@ExtendWith(OutputCaptureExtension.class)
class CallIT extends IntegrationTest {

    @Autowired
    Road road;
    @Autowired
    Trips trips;
    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    @Value("${local.server.port}")
    int port;

    TestApi api;
    Account rider;
    Account driver;

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
        api = new TestApi(port, redis);
        rider = api.rider();
        driver = api.driver();
        road.ready(driver.id(), Road.PICKUP);
        road.connect(rider.id());
    }

    private Answer call(UUID trip, String token) {
        return api.post("/api/v1/trips/" + trip + "/call", token, Map.of());
    }

    @Test
    void aNumberForEachOfThemWhileTheRideLasts(CapturedOutput log) {
        UUID trip = road.accepted(rider.id(), driver.id());
        Answer forRider = call(trip, rider.token());
        assertThat(forRider.status()).as(forRider.text()).isEqualTo(200);
        assertThat(forRider.body().path("number").asString()).as("a number no phone in India has").matches("\\+910\\d{9}");
        assertThat(Instant.parse(forRider.body().path("until").asString())).isBetween(Instant.now().plus(Duration.ofMinutes(14)), Instant.now().plus(Duration.ofMinutes(15)));
        Answer forDriver = call(trip, driver.token());
        assertThat(forDriver.status()).isEqualTo(200);
        for (Answer answer : new Answer[]{forRider, forDriver}) {
            assertThat(answer.text()).doesNotContain(rider.phone().substring(3), driver.phone().substring(3), "Ravi");
            assertThat(answer.body().properties()).hasSize(2);
        }
        is(call(trip, road.login(road.rider()).token()), 404, "TRIP_NOT_FOUND");
        assertThat(call(trip, null).status()).isEqualTo(401);
        assertThat(call(trip, road.login(road.admin()).token()).status()).isEqualTo(403);

        trips.cancel(trip, rider.id(), com.uber.trip.CancelReason.CHANGED_MIND);
        is(call(trip, rider.token()), 409, "NOBODY_TO_CALL");
        is(call(trip, driver.token()), 409, "NOBODY_TO_CALL");
        assertThat(log.getAll()).doesNotContain(rider.phone().substring(3), driver.phone().substring(3));
    }

    @Test
    void nobodyToCallBeforeAndAfter() {
        road.disconnect(driver.id());
        UUID waiting = road.book(rider.id()).tripId();
        is(call(waiting, rider.token()), 409, "NOBODY_TO_CALL");
        trips.cancel(waiting, rider.id(), com.uber.trip.CancelReason.CHANGED_MIND);
        road.connect(driver.id());
        UUID trip = road.started(rider.id(), driver.id());
        assertThat(call(trip, driver.token()).status()).isEqualTo(200);
        trips.complete(trip, driver.id());
        is(call(trip, driver.token()), 409, "NOBODY_TO_CALL");
    }

    /** The stand-in connects nobody: production does not start with it. */
    @Test
    void theStandInIsForDevelopmentOnly() {
        AuthProperties production = AuthPropertiesFixture.withIntegrations(KEYS, "0x4AAAAAAA-real-looking-secret", false);
        assertThatThrownBy(() -> new CallConfig().numberMasking("stand-in", production)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("development only");
        assertThatThrownBy(() -> new CallConfig().numberMasking("exotel", production)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unknown provider");
    }
}
