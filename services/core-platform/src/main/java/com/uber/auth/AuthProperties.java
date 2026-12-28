package com.uber.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import org.hibernate.validator.constraints.time.DurationMax;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Settings under {@code uber.auth} (application.yml). The secrets have no default:
 * they come from the environment (infra/.env locally), and the app refuses to
 * start without them.
 */
@ConfigurationProperties("uber.auth")
@Validated
public record AuthProperties(
        @NotBlank String issuer,
        @NotBlank String audience,
        @NotNull Duration accessTokenTtl,
        @NotNull Duration refreshTokenTtl,
        /* How long the previous refresh token still answers, for parallel refreshes
           from one app. At most a minute: it is also how long a copied token works. */
        @NotNull @DurationMax(minutes = 1) Duration refreshReuseGrace,
        /* RS256 signing key: base64 of a PKCS#8 DER RSA private key (2048 bits or more). */
        @NotBlank String jwtPrivateKey,
        /* Published and accepted too, while the key is being changed (docs/KEYS.md); same form. */
        @NotNull List<String> jwtOtherKeys,
        /* HMAC-SHA256 key for users.phone_hash: base64, at least 32 bytes. The one key that cannot be
           changed: with another one, nobody would be found by their number any more. */
        @NotBlank String phonePepper,
        /* AES-256-GCM key for numbers and mail addresses: base64, 32 bytes. */
        @NotBlank String piiKey,
        /* Its number, in users.pii_key_version: each new key gets the next one. */
        @Positive short piiKeyVersion,
        /* Can still be read, until PiiReencryption has written everything with the new one. */
        @NotNull List<String> piiOtherKeys,
        @Valid @NotNull PasswordHashing passwordHashing,
        @Valid @NotNull Captcha captcha,
        @Valid @NotNull UserBloomFilter userBloomFilter,
        @Valid @NotNull Otp otp,
        /* Allows test integrations (Cloudflare test secrets, a chat instead of SMS, mail without TLS). Local runs and tests only. */
        boolean devIntegrationsAllowed) {

    /** Without the keys: settings end up in logs. */
    @Override
    public String toString() {
        return "AuthProperties[issuer=" + issuer + ", audience=" + audience + "]";
    }

    /** At most {@code maxConcurrent} Argon2id hashes at once (0 = half the CPUs). */
    public record PasswordHashing(@PositiveOrZero int maxConcurrent, @NotNull Duration maxWait) {
    }

    /**
     * When a login needs a CAPTCHA first: so many failures for one phone, from one client
     * address, or of everybody together, each within its window.
     */
    public record Captcha(
            @NotBlank String secretKey,
            @NotNull URI verifyUrl,
            @NotNull Duration timeout,
            @Positive int phoneFailThreshold,
            @NotNull Duration phoneWindow,
            @Positive int ipFailThreshold,
            @NotNull Duration ipWindow,
            @Positive int allFailThreshold,
            @NotNull Duration allWindow) {

        @Override
        public String toString() {
            return "Captcha[" + verifyUrl + "]";
        }
    }

    public record UserBloomFilter(@Positive long capacity, @Positive double errorRate) {
    }

    /**
     * Codes that prove a phone number, an e-mail address or a login (otp.Codes).
     *
     * @param resendAfter    a second request before that sends nothing
     * @param allowedNumbers whole numbers in E.164 form
     */
    public record Otp(
            @NotNull @DurationMax(minutes = 10) Duration codeTtl,
            @Min(1) @Max(10) int maxAttempts,
            @NotNull Duration resendAfter,
            @Positive int sendsPerAddress,
            @NotNull Duration sendWindow,
            @Positive int sendsPerAddressPerDay,
            @Positive int sendsPerMinute,
            @Positive int adminSendsPerMinute,
            @NotNull @DurationMax(minutes = 30) Duration verificationTtl,
            @NotEmpty List<Pattern> allowedNumbers) {
    }
}
