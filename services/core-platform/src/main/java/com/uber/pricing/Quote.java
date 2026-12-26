package com.uber.pricing;

import com.uber.routing.GeoPoint;

import java.util.Map;
import java.util.UUID;

/**
 * The price of one trip for one rider, for every kind of car. It is not stored:
 * the rider's phone keeps it, signed (see QuoteTokens), and sends it back to book.
 *
 * @param amounts      fare per kind of car in the smallest unit of the currency
 * @param surgePercent 140 = 1.4x, already in the amounts
 * @param estimated    the map service did not answer; distance and time are estimates
 * @param expiresAtMs  Unix time in milliseconds
 */
public record Quote(UUID id, UUID riderId, String cityId, GeoPoint pickup, GeoPoint drop, String pickupH3,
                    String currency, Map<VehicleTier, Long> amounts, int surgePercent,
                    long distanceMeters, long durationSeconds, boolean estimated, long expiresAtMs) {
}
