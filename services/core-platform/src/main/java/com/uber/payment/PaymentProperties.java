package com.uber.payment;

import com.uber.common.resilience.CircuitBreakers;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.net.URI;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;

/**
 * Settings under {@code uber.payments} (application.yml).
 *
 * @param taxPercent         inside the fare, on top of the net price: of 105 rupees, 5 are tax
 * @param platformFeePercent of the net price; the rest is the driver's
 * @param timeZone           in which a day of the books begins and ends
 * @param reconcileAt        when the day before is compared, in that time zone
 */
@ConfigurationProperties("uber.payments")
@Validated
public record PaymentProperties(
        @Min(0) @Max(40) int taxPercent,
        @Min(0) @Max(50) int platformFeePercent,
        @NotNull ZoneId timeZone,
        @NotNull LocalTime reconcileAt,
        @Valid @NotNull Provider provider) {

    /**
     * @param name          "simulator" is refused outside of development: it says "paid" and moves no money
     * @param webhookSecret what the provider signs its messages with; whoever has it can say that a trip is paid
     * @param webhookOtherSecrets accepted too, while the provider changes to a new one (docs/KEYS.md)
     * @param timeout       for a whole call
     * @param answerWithin  so long we wait for the provider's message before we ask by ourselves
     * @param parallel      calls at the same time from this pod
     */
    public record Provider(@NotBlank String name, @NotNull URI url, @NotBlank String apiKey, @NotBlank String webhookSecret,
                           @NotNull List<String> webhookOtherSecrets,
                           @NotNull @DurationMin(millis = 100) Duration timeout,
                           @NotNull @DurationMin(millis = 100) Duration answerWithin,
                           @Positive int parallel,
                           @Valid @NotNull CircuitBreakers.Settings circuitBreaker) {

        /** Without the two secrets: settings end up in logs. */
        @Override
        public String toString() {
            return "Provider[" + name + ", " + url + "]";
        }
    }
}
