package com.uber.payment;

import java.time.Instant;
import java.util.UUID;

/**
 * A row of the table payments: what a trip costs whom.
 *
 * @param refunded how much of it support has given back; it may still be on its way
 * @param paidBy   the order that brought the money: a refund names it
 */
record Payment(UUID paymentId, UUID tripId, Kind kind, UUID riderId, UUID driverId, String currency, long amount,
               long tax, long platformFee, long driverShare, Status status, long refunded, String failureCode,
               Instant createdAt, Instant paidAt, UUID paidBy) {

    static final String COLUMNS = """
            payment_id, trip_id, kind, rider_id, driver_id, currency, amount, tax, platform_fee, driver_share, status, refunded,
            failure_code, created_at, paid_at, paid_by""";

    enum Kind { FARE, CANCELLATION_FEE }

    enum Status {
        /** The provider has not decided yet. */
        PENDING,
        PAID,
        /** Declined: the rider owes it, and pays before the next trip. */
        FAILED,
        /** Never paid, and support let it go. */
        WAIVED
    }

    Split split() {
        return new Split(tax, platformFee, driverShare);
    }
}
