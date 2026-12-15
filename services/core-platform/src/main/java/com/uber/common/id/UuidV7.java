package com.uber.common.id;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

/**
 * UUID version 7 (RFC 9562): 48 bits of Unix milliseconds, then random bits. The
 * same layout as the database's {@code uuid_generate_v7()}, so IDs made here and
 * there sort together by creation time.
 *
 * <p>Made in the app rather than by the database so the ID is known before the
 * INSERT: a new user's ID goes into the Bloom filter first.
 */
public final class UuidV7 {

    private static final SecureRandom RANDOM = new SecureRandom();

    private UuidV7() {
    }

    public static UUID next() {
        long millis = System.currentTimeMillis();
        long mostSigBits = (millis << 16) | 0x7000L | (RANDOM.nextInt() & 0x0FFFL);   // version 7
        long leastSigBits = (RANDOM.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L; // variant 10
        return new UUID(mostSigBits, leastSigBits);
    }

    /** The smallest version-7 UUID for this instant: every ID created at or after it sorts at or after it. */
    public static UUID lowerBound(Instant instant) {
        return new UUID((instant.toEpochMilli() << 16) | 0x7000L, 0x8000_0000_0000_0000L);
    }

    /** The creation time inside a version-7 UUID. */
    public static Instant timestamp(UUID id) {
        if (id.version() != 7) {
            throw new IllegalArgumentException("not a version-7 UUID");
        }
        return Instant.ofEpochMilli(id.getMostSignificantBits() >>> 16);
    }
}
