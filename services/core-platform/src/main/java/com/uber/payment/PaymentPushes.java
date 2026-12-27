package com.uber.payment;

import com.uber.common.id.UuidV7;
import com.uber.common.tracing.Tracing;
import com.uber.gateway.GatewayClient;
import com.uber.grpc.dispatch.v1.PaymentUpdated;
import com.uber.grpc.dispatch.v1.PushTripEventRequest;
import com.uber.payment.Payments.PaymentDecided;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Shows the rider that a payment has worked, or was declined. A phone that is not connected
 * hears nothing, and finds it in the receipt: the next booking says so too.
 */
@Component
class PaymentPushes {

    private final GatewayClient gateway;

    PaymentPushes(GatewayClient gateway) {
        this.gateway = gateway;
    }

    /** On a thread of its own: the provider that has sent the webhook is waiting for our answer. */
    @EventListener
    void tell(PaymentDecided decided) {
        Tracing.start("payment-push", () -> gateway.event(PushTripEventRequest.newBuilder()
                .setEventId(UuidV7.next().toString()).setTripId(decided.tripId().toString()).setTargetUserId(decided.riderId().toString())
                .setPaymentUpdated(PaymentUpdated.newBuilder().setPaid(decided.status().equals("PAID"))
                        .setAmountMinorUnits(decided.amount()).setCurrency(decided.currency()))
                .build()));
    }
}
