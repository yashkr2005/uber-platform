package com.uber.support;

import com.uber.auth.AuthProperties;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

/** AuthProperties for unit tests, with the same defaults as application.yml. */
public final class AuthPropertiesFixture {

    private AuthPropertiesFixture() {
    }

    public static AuthProperties with(TestKeys keys, int maxConcurrentHashes, Duration maxWait) {
        return build(keys, List.of(), (short) 1, List.of(), maxConcurrentHashes, maxWait, "secret", false);
    }

    /** While a key is being changed: the keys in use are those of {@code keys}, the others are accepted too. */
    public static AuthProperties whileChanging(TestKeys keys, List<String> otherJwtKeys, int piiKeyVersion, List<String> otherPiiKeys) {
        return build(keys, otherJwtKeys, (short) piiKeyVersion, otherPiiKeys, 0, Duration.ofSeconds(1), "secret", false);
    }

    public static AuthProperties with(TestKeys keys) {
        return with(keys, 0, Duration.ofSeconds(1));
    }

    /** For the startup guards: a chosen CAPTCHA secret and dev-integrations flag. */
    public static AuthProperties withIntegrations(TestKeys keys, String captchaSecret, boolean devIntegrationsAllowed) {
        return build(keys, List.of(), (short) 1, List.of(), 0, Duration.ofSeconds(1), captchaSecret, devIntegrationsAllowed);
    }

    private static AuthProperties build(TestKeys keys, List<String> otherJwtKeys, short piiKeyVersion, List<String> otherPiiKeys,
                                        int maxConcurrentHashes, Duration maxWait, String captchaSecret, boolean devIntegrationsAllowed) {
        return new AuthProperties(
                "uber-platform", "uber-apps", Duration.ofMinutes(15), Duration.ofDays(7), Duration.ofSeconds(10),
                keys.signingKeyPkcs8(), otherJwtKeys, keys.phonePepper(), keys.piiKey(), piiKeyVersion, otherPiiKeys,
                new AuthProperties.PasswordHashing(maxConcurrentHashes, maxWait),
                new AuthProperties.Captcha(captchaSecret, URI.create("http://127.0.0.1:1/siteverify"), Duration.ofMillis(500),
                        3, Duration.ofMinutes(15), 10, Duration.ofMinutes(10), 120, Duration.ofMinutes(1)),
                new AuthProperties.UserBloomFilter(1_000, 0.001),
                new AuthProperties.Otp(Duration.ofMinutes(5), 5, Duration.ofSeconds(30), 3, Duration.ofMinutes(10), 10, 300, 30,
                        Duration.ofMinutes(10), List.of(Pattern.compile("\\+91[6-9]\\d{9}"))),
                devIntegrationsAllowed);
    }
}
