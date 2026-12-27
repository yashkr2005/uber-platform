package com.uber.trip;

import com.uber.common.crypto.HmacKeys;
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

    private final HmacKeys keys;

    public RidePins(TripProperties properties) {
        this.keys = new HmacKeys(properties.pinKey(), properties.pinOtherKeys(), "uber.trips.pin-key");
    }

    public String pin(UUID tripId, int version) {
        return digits(keys.sign(text(tripId, version)));
    }

    /** While the key is being changed, also the PIN that was on the rider's screen before. */
    boolean matches(String entered, UUID tripId, int version) {
        byte[] given = entered.getBytes(StandardCharsets.UTF_8);
        boolean right = false;
        for (byte[] signature : keys.signatures(text(tripId, version))) {
            right |= MessageDigest.isEqual(digits(signature).getBytes(StandardCharsets.UTF_8), given);
        }
        return right;
    }

    private static String text(UUID tripId, int version) {
        return tripId + ":" + version;
    }

    private static String digits(byte[] signature) {
        return String.format(Locale.ROOT, "%04d", Long.remainderUnsigned(ByteBuffer.wrap(signature).getLong(), 10_000));
    }
}
