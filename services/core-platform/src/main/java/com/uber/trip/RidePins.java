package com.uber.trip;

import com.uber.common.crypto.HmacKey;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.UUID;

/**
 * The four digits a rider tells the driver, so that the right person gets into the
 * right car.
 *
 * <p>The PIN is calculated from the trip, a counter and a secret key, and stored
 * nowhere. So a copy of the database, Redis or Kafka does not contain it, a restart
 * of Redis cannot lose it, and every pod knows it. A stored hash would only look
 * safer: with 10,000 possibilities it is guessed in a millisecond.
 *
 * <p>Raising the counter ({@code active_trips.pin_version}) makes a new PIN.
 */
@Component
public class RidePins {

    public static final int MAX_ATTEMPTS = 5;

    private final HmacKey key;

    public RidePins(TripProperties properties) {
        this.key = new HmacKey(properties.pinKey(), "uber.trips.pin-key");
    }

    public String pin(UUID tripId, int version) {
        long number = ByteBuffer.wrap(key.sign(tripId + ":" + version)).getLong();
        return String.format(Locale.ROOT, "%04d", Long.remainderUnsigned(number, 10_000));
    }

    boolean matches(String entered, UUID tripId, int version) {
        return MessageDigest.isEqual(pin(tripId, version).getBytes(StandardCharsets.UTF_8), entered.getBytes(StandardCharsets.UTF_8));
    }
}
