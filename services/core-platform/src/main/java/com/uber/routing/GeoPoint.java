package com.uber.routing;

import com.uber.common.web.ApiException;
import org.springframework.http.HttpStatus;

/** A position in degrees. Never NaN, infinite or off the globe, so nothing behind it has to check again. */
public record GeoPoint(double lat, double lng) {

    public GeoPoint {
        // Written so that NaN fails too: every comparison with NaN is false.
        if (!(lat >= -90 && lat <= 90 && lng >= -180 && lng <= 180)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_LOCATION",
                    "Latitude must be between -90 and 90, longitude between -180 and 180");
        }
    }

    /** The part of the town: the nearest point of a grid of 0.01 degrees, about a kilometre. */
    public GeoPoint area() {
        return new GeoPoint(Math.round(lat * 1e2) / 1e2, Math.round(lng * 1e2) / 1e2);
    }

    /**
     * The nearest point of a grid of 0.0001 degrees, at most 8 m away: closer than
     * GPS in a city. So the phones in front of one building ask for the same route.
     */
    GeoPoint rounded() {
        return new GeoPoint(Math.round(lat * 1e4) / 1e4, Math.round(lng * 1e4) / 1e4);
    }
}
