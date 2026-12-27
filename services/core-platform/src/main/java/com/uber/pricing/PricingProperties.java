package com.uber.pricing;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import org.hibernate.validator.constraints.time.DurationMax;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Settings under {@code uber.pricing} (application.yml). */
@ConfigurationProperties("uber.pricing")
@Validated
public record PricingProperties(
        @Valid @NotNull QuoteSettings quote,
        @Valid @NotNull SurgeSettings surge,
        @NotEmpty Map<String, @Valid City> cities) {

    /**
     * @param signingKey at least 32 random bytes in base64; whoever has it can write any price
     * @param otherKeys  accepted too, while the key is being changed (docs/KEYS.md)
     */
    public record QuoteSettings(@NotBlank String signingKey, @NotNull List<String> otherKeys,
                                @NotNull @DurationMin(seconds = 10) @DurationMax(minutes = 15) Duration ttl) {

        /** Without the key: records print all their fields, and settings end up in logs. */
        @Override
        public String toString() {
            return "QuoteSettings[ttl=" + ttl + "]";
        }
    }

    /**
     * @param rounding        fares are a multiple of this: 100 = whole rupees
     * @param cancellationFee for a trip that is cancelled after the driver has set out; when, says CancellationFees
     */
    public record City(@NotNull @Pattern(regexp = "[A-Z]{3}") String currency, @Positive long rounding,
                       @PositiveOrZero long cancellationFee,
                       @NotEmpty Map<VehicleTier, @Valid Fare> fares) {
    }

    /** See SurgeCalculator for how these work together. All percents: 100 = normal price. */
    public record SurgeSettings(
            /* Fewer riders than this around a hexagon never raise its price. */
            @Positive int minRiders,
            /* So many riders per free driver are normal: not everyone who looks also books. */
            @Positive double normalRidersPerDriver,
            /* Each further rider per driver adds this much. */
            @Min(1) @Max(200) int percentPerRider,
            /* 200: more than twice the fare is not allowed (Motor Vehicle Aggregator Guidelines 2025). */
            @Min(100) @Max(200) int maxPercent,
            /* Most that a hexagon's price changes from one round to the next. */
            @Min(10) @Max(100) int maxStep,
            /* Most that it differs between two neighbouring hexagons. */
            @Min(10) @Max(100) int maxNeighbourGap,
            /* Below this share of the free drivers sending positions, supply is unknown: no surge. */
            @Min(1) @Max(100) int minDriversSeenPercent) {
    }
}
