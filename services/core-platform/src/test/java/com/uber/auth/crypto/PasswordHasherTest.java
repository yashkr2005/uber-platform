package com.uber.auth.crypto;

import com.uber.common.web.ApiException;
import com.uber.support.AuthPropertiesFixture;
import com.uber.support.TestKeys;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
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

    /**
     * A hash never waits, so on virtual threads a few at once hold every carrier
     * thread and freeze all other requests of the pod during a login rush.
     */
    @Test
    void hashesNeverRunOnTheRequestsVirtualThread() throws Exception {
        PasswordHasher hasher = new PasswordHasher(AuthPropertiesFixture.with(KEYS), new SimpleMeterRegistry());
        AtomicReference<Thread> request = new AtomicReference<>();
        AtomicReference<Thread> worker = new AtomicReference<>();

        request.set(Thread.ofVirtual().start(() -> hasher.withSlot(() -> {
            worker.set(Thread.currentThread());
            return null;
        })));
        request.get().join();

        assertThat(worker.get()).isNotNull().isNotSameAs(request.get());
        assertThat(worker.get().isVirtual()).isFalse();
    }

    @Test
    void byDefaultHalfTheCpusStayFreeForEveryoneElse() throws Exception {
        PasswordHasher hasher = new PasswordHasher(AuthPropertiesFixture.with(KEYS, 0, Duration.ofMillis(200)), new SimpleMeterRegistry());
        int half = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        CountDownLatch running = new CountDownLatch(half);
        CountDownLatch finish = new CountDownLatch(1);
        for (int i = 0; i < half; i++) {
            Thread.ofVirtual().start(() -> hasher.withSlot(() -> {
                running.countDown();
                return await(finish);
            }));
        }
        assertThat(running.await(5, TimeUnit.SECONDS)).as("half the CPUs may hash at once").isTrue();

        ApiException oneMore = catchThrowableOfType(ApiException.class, () -> hasher.withSlot(() -> null));
        finish.countDown();

        assertThat(oneMore).isNotNull();
        assertThat(oneMore.code()).isEqualTo("AUTH_BUSY");
    }

    @Test
    void aFailedHashThrowsItsOwnErrorAndFreesItsSlot() {
        PasswordHasher hasher = new PasswordHasher(AuthPropertiesFixture.with(KEYS, 1, Duration.ofMillis(200)), new SimpleMeterRegistry());
        IllegalStateException failure = new IllegalStateException("broken");

        assertThat(catchThrowable(() -> hasher.withSlot(() -> {
            throw failure;
        }))).isSameAs(failure);
        assertThat(hasher.withSlot(() -> "the only slot is free again")).isNotNull();
    }

    private static Object await(CountDownLatch latch) {
        try {
            return latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
