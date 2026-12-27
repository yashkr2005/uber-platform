package com.uber.auth.crypto;

import com.uber.common.resilience.Outages;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * After a change of the key for personal data (docs/KEYS.md), writes the numbers and mail
 * addresses of all users again, with the new one. Only then can the old key be thrown away,
 * and only then was the change worth it.
 *
 * <p>In small steps, while people use the app; every pod may help. Each step locks its rows
 * for some milliseconds and skips those that somebody else is working on. When nothing is
 * left to do, one look into an index per minute is all it costs.
 */
@Component
class PiiReencryption {

    private static final Logger log = LoggerFactory.getLogger(PiiReencryption.class);
    private static final int STEP = 200;
    private static final UUID FIRST = new UUID(0, 0);

    private record Row(UUID id, byte[] phone, byte[] email) {
    }

    /** What a step has done: {@code last} is null when it found nothing any more. */
    private record Step(UUID last, int unreadable) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final PiiCipher cipher;
    /** Users whose data still needs another key. */
    private volatile long left;
    /** Of those, the ones for which none of our keys fits. */
    private volatile long unreadable;

    PiiReencryption(JdbcClient jdbc, TransactionTemplate transaction, PiiCipher cipher, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.cipher = cipher;
        Gauge.builder("pii.other.key.users", () -> left)
                .description("Users whose personal data is not yet encrypted with the key in use: the old key is still needed").register(meters);
        Gauge.builder("pii.unreadable.users", () -> unreadable)
                .description("Users whose personal data fits none of our keys").register(meters);
    }

    @Scheduled(initialDelay = 15, fixedDelay = 60, timeUnit = TimeUnit.SECONDS)
    void run() {
        try {
            long before = left;
            int bad = 0;
            long rest = 0;
            Integer version = null;
            while ((version = nextVersionAfter(version)) != null) {
                if (version == cipher.keyVersion()) {
                    continue;
                }
                UUID last = FIRST;
                while (last != null) {
                    Step step = step(version, last);
                    last = step.last();
                    bad += step.unreadable();
                }
                rest += jdbc.sql("SELECT count(*) FROM users WHERE pii_key_version = :version").param("version", version).query(Long.class).single();
            }
            left = rest;
            unreadable = bad;
            if (bad > 0) {
                log.atError().addKeyValue("users", bad).log("pii_not_readable_with_any_key");
            }
            if (before > 0 && rest == 0) {
                log.atInfo().addKeyValue("key_version", cipher.keyVersion()).log("pii_written_with_new_key_old_one_not_needed_any_more");
            }
        } catch (DataAccessException | TransactionException e) {
            if (!Outages.isOutage(e)) {
                log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("pii_reencryption_failed_will_retry");
            }
        }
    }

    /** One look into the index for each version there is, not one at each user. */
    private Integer nextVersionAfter(Integer version) {
        return jdbc.sql("SELECT min(pii_key_version) FROM users WHERE pii_key_version > :version")
                .param("version", version == null ? 0 : version).query(Integer.class).optional().orElse(null);
    }

    private Step step(int version, UUID after) {
        return transaction.execute(status -> {
            List<Row> rows = jdbc.sql("""
                            SELECT id, phone_encrypted AS phone, email_encrypted AS email FROM users
                            WHERE pii_key_version = :version AND id > :after ORDER BY id LIMIT :step FOR UPDATE SKIP LOCKED""")
                    .param("version", version).param("after", after).param("step", STEP).query(Row.class).list();
            int bad = 0;
            for (Row row : rows) {
                try {
                    jdbc.sql("""
                                    UPDATE users SET phone_encrypted = :phone, email_encrypted = :email, pii_key_version = :version, version = version + 1
                                    WHERE id = :id""")
                            .param("phone", again(row.phone(), row.id())).param("email", again(row.email(), row.id()))
                            .param("version", cipher.keyVersion()).param("id", row.id()).update();
                } catch (IllegalStateException e) {
                    bad++;   // stays as it is: perhaps the right key is found again
                }
            }
            return new Step(rows.isEmpty() ? null : rows.getLast().id(), bad);
        });
    }

    private byte[] again(byte[] stored, UUID owner) {
        if (stored == null || Arrays.equals(stored, PiiCipher.nothing())) {
            return stored;   // no mail address, or a deleted account: only the number of the key changes
        }
        return cipher.encrypt(cipher.decrypt(stored, owner), owner);
    }
}
