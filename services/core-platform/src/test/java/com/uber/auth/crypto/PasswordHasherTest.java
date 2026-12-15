package com.uber.auth.crypto;

import com.uber.common.web.ApiException;
import com.uber.support.AuthPropertiesFixture;
import com.uber.support.TestKeys;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class PasswordHasherTest {

    private static final TestKeys KEYS = TestKeys.generate();

    @Test
    void storesAnArgon2idHashWithTheOwaspParameters() {
        PasswordHasher hasher = new PasswordHasher(AuthPropertiesFixture.with(KEYS), new SimpleMeterRegistry());
        String hash = hasher.hash("correct horse battery staple");

        assertThat(hash).startsWith("$argon2id$v=19$m=19456,t=2,p=1$").doesNotContain("correct horse");
        assertThat(hasher.hash("correct horse battery staple")).as("random salt").isNotEqualTo(hash);
        assertThat(hasher.matches("correct horse battery staple", hash)).isTrue();
        assertThat(hasher.matches("Correct horse battery staple", hash)).isFalse();
    }

    @Test
    void withoutAStoredHashItStillDoesTheWorkAndSaysNo() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        PasswordHasher hasher = new PasswordHasher(AuthPropertiesFixture.with(KEYS), meters);

        assertThat(hasher.matches("anything", null)).isFalse();
        assertThat(meters.counter("auth.password.operations", "operation", "verify").count()).isEqualTo(1);
    }

    @Test
    void whenEverySlotIsBusyItAnswers503InsteadOfQueueing() throws Exception {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        PasswordHasher hasher = new PasswordHasher(AuthPropertiesFixture.with(KEYS, 1, Duration.ofMillis(1)), meters);

        CountDownLatch started = new CountDownLatch(1);
        Thread holder = Thread.ofVirtual().start(() -> {
            started.countDown();
            for (int i = 0; i < 5; i++) {
                hasher.hash("keeps the only slot busy");   // ~5 x 30+ ms of Argon2id
            }
        });
        started.await();
        Thread.sleep(10);

        ApiException busy = catchThrowableOfType(ApiException.class, () -> hasher.hash("second caller"));
        holder.join();

        assertThat(busy).isNotNull();
        assertThat(busy.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(busy.code()).isEqualTo("AUTH_BUSY");
        assertThat(meters.counter("auth.password.busy").count()).isEqualTo(1);
    }
}
