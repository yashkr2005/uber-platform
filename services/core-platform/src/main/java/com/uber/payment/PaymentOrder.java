package com.uber.payment;

import java.util.UUID;

/**
 * A row of the table payment_orders: something the provider has to do for us.
 *
 * @param orderId     also the key that makes a repeated call one order at the provider
 * @param chargeId    for a refund: the charge whose money goes back
 * @param providerRef null as long as we have no answer that the provider knows it
 * @param traceParent of the ride, see {@link com.uber.common.tracing.Tracing}
 */
record PaymentOrder(UUID orderId, UUID paymentId, Kind kind, UUID chargeId, String currency, long amount, Status status,
                    String providerRef, int tries, String traceParent) {

    static final String COLUMNS = "order_id, payment_id, kind, charge_id, currency, amount, status, provider_ref, tries, trace_parent";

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

    enum Status { OPEN, SUCCEEDED, FAILED }

    PaymentProvider.Request request() {
        return new PaymentProvider.Request(orderId, kind.atProvider(), chargeId, amount, currency);
    }
}
