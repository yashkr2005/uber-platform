package com.uber.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import org.hibernate.validator.constraints.time.DurationMax;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.net.URI;
import java.time.Duration;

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
        /* HMAC-SHA256 key for users.phone_hash: base64, at least 32 bytes. */
        @NotBlank String phonePepper,
        /* AES-256-GCM key for users.phone_encrypted (key version 1): base64, 32 bytes. */
        @NotBlank String piiKey,
        @Valid @NotNull PasswordHashing passwordHashing,
        @Valid @NotNull Captcha captcha,
        @Valid @NotNull UserBloomFilter userBloomFilter) {

    /** At most {@code maxConcurrent} Argon2id hashes at once (0 = one per CPU). */
    public record PasswordHashing(@PositiveOrZero int maxConcurrent, @NotNull Duration maxWait) {
    }

    public record Captcha(
            @NotBlank String secretKey,
            @NotNull URI verifyUrl,
            @NotNull Duration timeout,
            @Positive int phoneFailThreshold,
            @NotNull Duration phoneWindow,
            @Positive int ipFailThreshold,
            @NotNull Duration ipWindow) {
    }

    public record UserBloomFilter(@Positive long capacity, @Positive double errorRate) {
    }
}
