package com.uber.payment;

import com.uber.auth.user.AccountEnd;
import com.uber.auth.user.UserEntity;
import com.uber.common.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Whoever owes a trip pays it before they delete their account. Otherwise a card that does not work
 * is a free ride with every new account of the same phone number.
 */
@Component
class PaymentsOfAccounts implements AccountEnd {

    private final JdbcClient jdbc;

    PaymentsOfAccounts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Also while the provider has not decided, and in the moment between the end of a trip and its payment: nobody knows yet whether the card works. */
    @Override
    public void accountEnds(UserEntity user) {
        if (jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM payments WHERE rider_id = :id AND status IN ('PENDING', 'FAILED'))
                            OR EXISTS (SELECT 1 FROM trips t WHERE t.rider_id = :id AND t.created_at > now() - interval '2 days'
                                       AND t.status IN ('COMPLETED', 'CANCELLED') AND t.final_fare > 0
                                       AND NOT EXISTS (SELECT 1 FROM payments p WHERE p.trip_id = t.trip_id))""")
                .param("id", user.getId()).query(Boolean.class).single()) {
            throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_DUE", "A trip is not paid yet. Pay it, or try again in a few minutes if the payment is still going on");
        }
    }
}
