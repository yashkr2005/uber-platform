package com.uber.pricing.api;

import com.uber.pricing.Quote;
import com.uber.pricing.Quotes;
import com.uber.pricing.VehicleTier;
import com.uber.routing.GeoPoint;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * The price of a trip before it is booked. For riders only (SecurityConfig). Who
 * asks is in the token, and the city follows from the pickup: a request can
 * choose neither.
 */
@RestController
public class QuoteController {

    private final Quotes quotes;

    public QuoteController(Quotes quotes) {
        this.quotes = quotes;
    }

    public record QuoteRequest(@NotNull Double pickupLat, @NotNull Double pickupLng, @NotNull Double dropLat, @NotNull Double dropLng) {
    }

    /** @param amount in the smallest unit of the currency: 12300 = 123 rupees */
    public record Option(VehicleTier vehicleTier, long amount) {
    }

    /**
     * @param quoteToken       to be sent back with the booking
     * @param expiresInSeconds a duration, because phone clocks are often wrong
     * @param surge            1.40 = 40% more than normal, already in the amounts; the app must show it
     */
    public record QuoteResponse(String quoteToken, long expiresInSeconds, String currency, List<Option> options, BigDecimal surge,
                                long distanceMeters, long durationSeconds, boolean estimated) {

        static QuoteResponse of(Quotes.Signed signed, long nowMs) {
            Quote q = signed.quote();
            return new QuoteResponse(signed.token(), (q.expiresAtMs() - nowMs) / 1000, q.currency(),
                    q.amounts().entrySet().stream().map(e -> new Option(e.getKey(), e.getValue())).toList(),
                    BigDecimal.valueOf(q.surgePercent(), 2), q.distanceMeters(), q.durationSeconds(), q.estimated());
        }
    }

    /** POST, not GET: it holds positions, and those do not belong in a URL that proxies log. */
    @PostMapping("/api/v1/quotes")
    public QuoteResponse quote(@AuthenticationPrincipal Jwt token, @Valid @RequestBody QuoteRequest request) {
        return QuoteResponse.of(quotes.create(UUID.fromString(token.getSubject()),
                new GeoPoint(request.pickupLat(), request.pickupLng()), new GeoPoint(request.dropLat(), request.dropLng())),
                System.currentTimeMillis());
    }
}
