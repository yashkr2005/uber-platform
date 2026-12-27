package com.uber.payment;

import com.uber.common.web.ApiException;
import com.uber.trip.BookingCheck;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Whoever has not paid for a trip pays before the next one. Otherwise a card that does not work is a free ride for ever. */
@Component
class OwedPayments implements BookingCheck {

    private final Payments payments;

    OwedPayments(Payments payments) {
        this.payments = payments;
    }

    @Override
    public void mayBook(UUID riderId) {
        payments.owedBy(riderId).ifPresent(trip -> {
            throw new ApiException(HttpStatus.PAYMENT_REQUIRED, "PAYMENT_DUE",
                    "The payment for an earlier trip was declined; pay it first: POST /api/v1/trips/" + trip + "/pay");
        });
    }
}
