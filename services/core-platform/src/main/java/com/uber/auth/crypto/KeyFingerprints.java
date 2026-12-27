package com.uber.auth.crypto;

import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Refuses to start with a key that is not the one this database was written with.
 *
 * <p>With a wrong pepper nobody would be found by their number: every login fails, and
 * everybody can sign up a second time. With a wrong key for personal data no message goes
 * out. Both look like a healthy start. So the first start writes down a fingerprint of each
 * key (table key_fingerprints, V8), and every later one compares.
 */
@Component
@DependsOnDatabaseInitialization
class KeyFingerprints {

    KeyFingerprints(JdbcClient jdbc, PhoneNumbers phones, PiiCipher pii) {
        Map.of("phone-pepper", phones.fingerprint(), "pii-v" + pii.keyVersion(), pii.fingerprint()).forEach((name, fingerprint) -> {
            jdbc.sql("INSERT INTO key_fingerprints (name, fingerprint) VALUES (:name, :fingerprint) ON CONFLICT (name) DO NOTHING")
                    .param("name", name).param("fingerprint", fingerprint).update();
            if (!fingerprint.equals(jdbc.sql("SELECT fingerprint FROM key_fingerprints WHERE name = :name").param("name", name).query(String.class).single())) {
                throw new IllegalStateException(name.equals("phone-pepper")
                        ? "uber.auth.phone-pepper is not the one this database was written with: nobody could log in"
                        : "uber.auth.pii-key is not the key number " + pii.keyVersion() + " of this database. A new key needs a new number (docs/KEYS.md)");
            }
        });
    }
}
