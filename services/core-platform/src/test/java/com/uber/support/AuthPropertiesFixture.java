package com.uber.support;

import com.uber.auth.AuthProperties;

import java.net.URI;
import java.time.Duration;

/** AuthProperties for unit tests, with the same defaults as application.yml. */
public final class AuthPropertiesFixture {

    private AuthPropertiesFixture() {
    }

    public static AuthProperties with(TestKeys keys, int maxConcurrentHashes, Duration maxWait) {
        return new AuthProperties(
                "uber-platform", "uber-apps", Duration.ofMinutes(15), Duration.ofDays(7), Duration.ofSeconds(10),
                keys.signingKeyPkcs8(), keys.phonePepper(), keys.piiKey(),
                new AuthProperties.PasswordHashing(maxConcurrentHashes, maxWait),
                new AuthProperties.Captcha("secret", URI.create("http://127.0.0.1:1/siteverify"), Duration.ofMillis(500),
                        3, Duration.ofMinutes(15), 10, Duration.ofMinutes(10)),
                new AuthProperties.UserBloomFilter(1_000, 0.001));
    }

    public static AuthProperties with(TestKeys keys) {
        return with(keys, 0, Duration.ofSeconds(1));
    }
}
