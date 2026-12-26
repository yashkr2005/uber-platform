package com.uber.pricing;

import com.uber.common.id.UuidV7;
import com.uber.common.web.ApiException;
import com.uber.pricing.PricingProperties.City;
import com.uber.pricing.surge.RiderDemand;
import com.uber.pricing.surge.Surge;
import com.uber.routing.GeoPoint;
import com.uber.routing.Hexagons;
import com.uber.routing.Route;
import com.uber.routing.Routes;
import com.uber.routing.RoutingProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;

/**
 * Upfront prices: what the rider sees is what the rider pays. The price is
 * calculated once, here, and comes back with the booking as a signed token, so
 * neither the rider nor a surge that changes meanwhile can alter it.
 *
 * <p>Needs neither Redis nor Kafka nor the map service: without them the surge is
 * 1.0x and the distance an estimate. Only {@link #redeem} needs Redis.
 */
@Service
public class Quotes {

    /** The mark "used" outlives the quote, in case the clocks of two pods differ. */
    private static final Duration CLOCK_MARGIN = Duration.ofMinutes(1);

    private final PricingProperties properties;
    private final Routes routes;
    private final Hexagons hexagons;
    private final Surge surge;
    private final RiderDemand demand;
    private final QuoteTokens tokens;
    private final StringRedisTemplate redis;
    private final MeterRegistry meters;

    public Quotes(PricingProperties properties, RoutingProperties routing, Routes routes, Hexagons hexagons, Surge surge,
                  RiderDemand demand, JsonMapper json, StringRedisTemplate redis, MeterRegistry meters) {
        if (!properties.cities().containsKey(routing.city())) {
            throw new IllegalStateException("uber.pricing.cities has no fares for " + routing.city() + ", the city of the map");
        }
        this.properties = properties;
        this.routes = routes;
        this.hexagons = hexagons;
        this.surge = surge;
        this.demand = demand;
        this.tokens = new QuoteTokens(properties.quote().signingKey(), json);
        this.redis = redis;
        this.meters = meters;
        for (String result : new String[]{"ok", "expired", "used", "invalid"}) {
            meters.counter("pricing.quotes.redeemed", "result", result);
        }
        meters.counter("pricing.quotes", "surge", "yes");
        meters.counter("pricing.quotes", "surge", "no");
    }

    public record Signed(Quote quote, String token) {
    }

    /** @throws ApiException 422 when nobody can drive this trip (see Routes) */
    public Signed create(UUID riderId, GeoPoint pickup, GeoPoint drop) {
        String cityId = routes.cityAt(pickup);
        Route route = routes.between(pickup, drop);
        String cell = hexagons.cellAt(pickup);
        demand.add(cityId, riderId, cell);
        int surgePercent = surge.percentAt(cityId, cell);

        City city = properties.cities().get(cityId);
        Map<VehicleTier, Long> amounts = new EnumMap<>(VehicleTier.class);
        city.fares().forEach((tier, fare) -> amounts.put(tier, fare.amount(route, surgePercent, city.rounding())));

        Quote quote = new Quote(UuidV7.next(), riderId, cityId, pickup, drop, cell, city.currency(), amounts, surgePercent,
                route.distanceMeters(), route.durationSeconds(), route.estimated(),
                System.currentTimeMillis() + properties.quote().ttl().toMillis());
        meters.counter("pricing.quotes", "surge", surgePercent > 100 ? "yes" : "no").increment();
        return new Signed(quote, tokens.sign(quote));
    }

    /**
     * Checks a token that came back with a booking and uses it up. The same
     * booking may do this again (a retry after a lost answer), any other may not.
     *
     * <p>Without Redis this fails with 503: nobody could tell whether the quote
     * was used already. After a 503 it may be used, by this booking: Redis can
     * carry out a call whose answer came too late. So a retry has to bring the
     * same booking ID.
     *
     * @throws ApiException 400 QUOTE_INVALID (changed, made up, or another rider's), 409 QUOTE_EXPIRED,
     *                      400 TIER_NOT_OFFERED, 409 QUOTE_ALREADY_USED
     */
    public Quote redeem(String token, UUID riderId, VehicleTier tier, UUID bookingId) {
        Quote quote;
        try {
            quote = tokens.read(token);
            if (!quote.riderId().equals(riderId)) {
                throw QuoteTokens.invalid();   // the same answer: it does not confirm that somebody else has this quote
            }
        } catch (ApiException e) {
            redeemed("invalid");
            throw e;
        }
        long remaining = quote.expiresAtMs() - System.currentTimeMillis();
        if (remaining <= 0) {
            redeemed("expired");
            throw new ApiException(HttpStatus.CONFLICT, "QUOTE_EXPIRED", "This price has expired; ask for a new one");
        }
        if (!quote.amounts().containsKey(tier)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "TIER_NOT_OFFERED", "This price does not cover that kind of car");
        }
        String key = "quote:used:" + quote.id();
        String booking = bookingId.toString();
        boolean first = Boolean.TRUE.equals(redis.opsForValue()
                .setIfAbsent(key, booking, Duration.ofMillis(remaining).plus(CLOCK_MARGIN)));
        if (!first && !booking.equals(redis.opsForValue().get(key))) {
            redeemed("used");
            throw new ApiException(HttpStatus.CONFLICT, "QUOTE_ALREADY_USED", "This price was used for another booking; ask for a new one");
        }
        redeemed("ok");
        return quote;
    }

    private void redeemed(String result) {
        meters.counter("pricing.quotes.redeemed", "result", result).increment();
    }
}
