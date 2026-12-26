package com.uber.trip;

import com.uber.auth.user.AccountEnd;
import com.uber.auth.user.UserEntity;
import com.uber.common.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Nobody leaves in the middle of a trip: the other one would sit in a car with a deleted account. */
@Component
class TripsOfAccounts implements AccountEnd {

    private final JdbcClient jdbc;

    TripsOfAccounts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void accountEnds(UserEntity user) {
        if (jdbc.sql("SELECT EXISTS (SELECT 1 FROM active_trips WHERE rider_id = :id OR driver_id = :id)")
                .param("id", user.getId()).query(Boolean.class).single()) {
            throw new ApiException(HttpStatus.CONFLICT, "TRIP_NOT_OVER", "End your trip first");
        }
    }
}
