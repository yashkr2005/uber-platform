package com.uber.support;

import com.uber.auth.AuthProperties;

import java.net.URI;
import java.time.Duration;
import java.util.List;

/** AuthProperties for unit tests, with the same defaults as application.yml. */
public final class AuthPropertiesFixture {

    private AuthPropertiesFixture() {
    }

    public static AuthProperties with(TestKeys keys, int maxConcurrentHashes, Duration maxWait) {
        return build(keys, maxConcurrentHashes, maxWait, "secret", "dev-outbox", false);
    }

    public static AuthProperties with(TestKeys keys) {
        return with(keys, 0, Duration.ofSeconds(1));
    }

    /** For the startup guards: a chosen CAPTCHA secret, SMS provider and dev-integrations flag. */
    public static AuthProperties withIntegrations(TestKeys keys, String captchaSecret, String smsProvider,
                                                  boolean devIntegrationsAllowed) {
        return build(keys, 0, Duration.ofSeconds(1), captchaSecret, smsProvider, devIntegrationsAllowed);
    }

    private static AuthProperties build(TestKeys keys, int maxConcurrentHashes, Duration maxWait, String captchaSecret,
                                        String smsProvider, boolean devIntegrationsAllowed) {
        return new AuthProperties(
                "uber-platform", "uber-apps", Duration.ofMinutes(15), Duration.ofDays(7), Duration.ofSeconds(10),
                keys.signingKeyPkcs8(), keys.phonePepper(), keys.piiKey(),
                new AuthProperties.PasswordHashing(maxConcurrentHashes, maxWait),
                new AuthProperties.Captcha(captchaSecret, URI.create("http://127.0.0.1:1/siteverify"), Duration.ofMillis(500),
                        3, Duration.ofMinutes(15), 10, Duration.ofMinutes(10)),
                new AuthProperties.UserBloomFilter(1_000, 0.001),
                new AuthProperties.Otp(Duration.ofMinutes(5), 5, 3, Duration.ofMinutes(10), 10, 300,
                        Duration.ofMinutes(10), List.of("+91"), smsProvider),
                devIntegrationsAllowed);
    }
}
