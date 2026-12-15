package com.uber.auth.crypto;

import com.uber.auth.AuthProperties;
import com.uber.common.web.ApiException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Argon2id password hashing with the OWASP parameters: 19 MiB of memory, 2
 * passes, 1 lane. Memory-hard, so GPU cracking rigs gain little.
 *
 * <p>Each hash holds 19 MiB for ~50 ms. With virtual threads nothing else limits
 * how many run at once, so a login flood could exhaust the heap: at most
 * {@code maxConcurrent} run together, and a caller that cannot get a slot
 * within {@code maxWait} gets 503 instead of piling up.
 */
@Component
public class PasswordHasher {

    private static final int MEMORY_KIB = 19 * 1024;

    private final Argon2PasswordEncoder encoder = new Argon2PasswordEncoder(16, 32, 1, MEMORY_KIB, 2);
    private final Semaphore slots;
    private final Duration maxWait;
    private final String dummyHash;
    private final Counter hashes;
    private final Counter verifications;
    private final Counter busy;

    public PasswordHasher(AuthProperties properties, MeterRegistry meters) {
        AuthProperties.PasswordHashing config = properties.passwordHashing();
        int limit = config.maxConcurrent() > 0 ? config.maxConcurrent() : Runtime.getRuntime().availableProcessors();
        this.slots = new Semaphore(limit);
        this.maxWait = config.maxWait();
        this.dummyHash = encoder.encode(UUID.randomUUID().toString());
        this.hashes = meters.counter("auth.password.operations", "operation", "hash");
        this.verifications = meters.counter("auth.password.operations", "operation", "verify");
        this.busy = meters.counter("auth.password.busy");
    }

    public String hash(String password) {
        return withSlot(() -> {
            hashes.increment();
            return encoder.encode(password);
        });
    }

    /**
     * Does the full Argon2id work even when there is no stored hash (unknown
     * phone), so the time a login takes does not reveal whether the account exists.
     */
    public boolean matches(String password, String storedHashOrNull) {
        boolean matched = withSlot(() -> {
            verifications.increment();
            return encoder.matches(password, storedHashOrNull != null ? storedHashOrNull : dummyHash);
        });
        return matched && storedHashOrNull != null;
    }

    private <T> T withSlot(Supplier<T> work) {
        boolean acquired;
        try {
            acquired = slots.tryAcquire(maxWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            acquired = false;
        }
        if (!acquired) {
            busy.increment();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_BUSY", "Too many sign-ins right now; try again shortly");
        }
        try {
            return work.get();
        } finally {
            slots.release();
        }
    }
}
