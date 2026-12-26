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
}
