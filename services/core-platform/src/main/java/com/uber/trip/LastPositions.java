package com.uber.trip;

import com.uber.routing.GeoPoint;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Where a driver's phone was in the last half minute. location-gateway writes it (internal/location/store.go). */
@Component
public class LastPositions {

    private final StringRedisTemplate redis;

    LastPositions(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** @return empty if the phone is silent. @throws DataAccessException if Redis is */
    public Optional<GeoPoint> of(String cityId, UUID driverId) {
        List<Object> at = redis.opsForHash().multiGet("driver:loc:{" + cityId + "}:" + driverId, List.of("lat", "lng"));
        return at.get(0) == null || at.get(1) == null ? Optional.empty()
                : Optional.of(new GeoPoint(Double.parseDouble(at.get(0).toString()), Double.parseDouble(at.get(1).toString())));
    }

    /** The same, for whoever can live without it. */
    Optional<GeoPoint> ifKnown(String cityId, UUID driverId) {
        try {
            return of(cityId, driverId);
        } catch (DataAccessException | NumberFormatException e) {
            return Optional.empty();
        }
    }
}
