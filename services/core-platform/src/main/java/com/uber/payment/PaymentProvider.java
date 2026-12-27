package com.uber.payment;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The company that moves the money. A real one is a second class behind this interface;
 * for now there is {@link HttpPaymentProvider}, which talks to the simulator of the
 * development stack.
 */
public interface PaymentProvider {

    enum Status { PROCESSING, SUCCEEDED, FAILED }

    /**
     * What the provider says about an order.
     *
     * @param orderId     ours; the provider repeats it everywhere
     * @param failureCode its word for why it was declined, only for FAILED
     * @param createdAt   by the provider's clock
     */
    record OrderState(UUID orderId, String kind, String reference, Status status, long amount, String currency,
                      String failureCode, Instant createdAt) {
    }

    /** @param chargeId for a refund: the charge whose money goes back, else null */
    record Request(UUID orderId, String kind, UUID chargeId, long amount, String currency) {
    }

    /**
     * No usable answer. Nobody knows whether the provider has done it, so the caller has to ask again
     * with the same order ID, never with a new one.
     */
    final class Unavailable extends RuntimeException {
        public Unavailable(String message) {
            super(message, null, false, false);
        }
    }

    /** The same order ID twice is one order: the second answer says what became of the first. */
    OrderState submit(Request request);

    /** Empty: the provider has never heard of this order. */
    Optional<OrderState> look(UUID orderId);

    /** Everything the provider created from one moment until just before another, a page at a time. */
    void statement(Instant from, Instant to, Consumer<List<OrderState>> page);
}
