package com.uber.payment;

import com.uber.common.id.UuidV7;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

/**
 * A row of the table payment_orders: something the provider has to do for us.
 *
 * @param orderId     also the key that makes a repeated call one order at the provider, see {@link #id}
 * @param chargeId    for a refund: the charge whose money goes back
 * @param refundOf    for a refund that goes out again: the first one. All orders that name it, and the first itself, are one debt
 * @param providerRef null as long as we have no answer that the provider knows it
 * @param traceParent of the ride, see {@link com.uber.common.tracing.Tracing}
 */
record PaymentOrder(UUID orderId, UUID paymentId, Kind kind, UUID chargeId, UUID refundOf, String currency, long amount, Status status,
                    String providerRef, int tries, String traceParent) {

    static final String COLUMNS = "order_id, payment_id, kind, charge_id, refund_of, currency, amount, status, provider_ref, tries, trace_parent";

    enum Kind {
        CHARGE,
        /** Support has decided it, and the books have an entry about it. */
        REFUND,
        /** Money that came twice, or a refund that has to go out again: the books know already that we owe it. */
        RETURN;

        /** For the provider there are only two. */
        String atProvider() {
            return this == CHARGE ? "charge" : "refund";
        }
    }

    enum Status {
        OPEN, SUCCEEDED, FAILED,
        /** Withdrawn before the provider has heard of it: the refund it was to replace went through after all. */
        CANCELLED
    }

    /**
     * The same order of the same trip has the same ID, for ever. If the database is lost and a backup from a minute ago
     * takes its place, the payments of that minute are ordered a second time. The provider then knows the ID, and says
     * "paid already" instead of charging the rider again.
     *
     * <p>A UUID of version 7 with the time of the trip. The number comes right after it, so the orders of a trip sort in their order.
     *
     * @param number the first order of a payment is 1, whatever its kind
     */
    static UUID id(UUID tripId, Kind kind, int number) {
        if (number < 1 || number > 0xFFF) {
            throw new IllegalArgumentException("order number " + number);
        }
        ByteBuffer hash;
        try {
            hash = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest((tripId + " " + kind + " " + number).getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);   // every Java has it
        }
        return new UUID(UuidV7.lowerBound(UuidV7.timestamp(tripId)).getMostSignificantBits() | number, hash.getLong() & 0x3FFF_FFFF_FFFF_FFFFL | 0x8000_0000_0000_0000L);
    }

    /** What the provider says is about what we have asked for. */
    boolean matches(PaymentProvider.OrderState state) {
        return state.amount() == amount && state.currency().equals(currency) && state.kind().equals(kind.atProvider());
    }

    PaymentProvider.Request request() {
        return new PaymentProvider.Request(orderId, kind.atProvider(), chargeId, amount, currency);
    }
}
