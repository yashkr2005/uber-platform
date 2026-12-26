package com.uber.auth.message;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMax;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.net.URI;
import java.time.Duration;
import java.util.List;

/**
 * Settings under {@code uber.messages}. In each list the first provider is tried first;
 * those without a key are left out ({@link Providers}).
 *
 * @param timeout for connecting and for each answer of a provider
 * @param from    sender of the e-mails; must belong to a domain verified with the provider
 */
@ConfigurationProperties("uber.messages")
@Validated
public record MessageProperties(@NotNull @DurationMax(seconds = 5) Duration timeout, @NotBlank String from, @NotEmpty List<String> sms,
                                @Valid @NotNull Telegram telegram, @NotEmpty List<@Valid Smtp> email) {

    /** A bot writes to one chat, whatever the number: for development. */
    public record Telegram(@NotNull URI apiUrl, String botToken, String chatId) {
        /** Without the token. */
        @Override
        public String toString() {
            return "Telegram{" + apiUrl + "}";
        }
    }

    /** @param tls false only for a mail server on this machine */
    public record Smtp(@NotBlank String name, @NotBlank String host, @Min(1) @Max(65535) int port, boolean tls, boolean login,
                       String username, String password) {
        /** Without the login. */
        @Override
        public String toString() {
            return "Smtp{" + name + "}";
        }
    }
}
