package com.uber.safety;

import com.uber.auth.user.AccountEnd;
import com.uber.auth.user.UserEntity;
import com.uber.common.web.ApiException;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * While somebody may be in danger, nobody who was in that car can delete their account: with it
 * would go the name, the number and the plate that those who help, or the police, ask for.
 */
@Component
@Order(1)   // before a payment that is still going on: that reason is gone in a minute, this one is not
class CasesOfAccounts implements AccountEnd {

    private final JdbcClient jdbc;

    CasesOfAccounts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void accountEnds(UserEntity user) {
        if (jdbc.sql("SELECT EXISTS (SELECT 1 FROM safety_cases WHERE (rider_id = :id OR driver_id = :id) AND urgent AND status <> 'CLOSED')")
                .param("id", user.getId()).query(Boolean.class).single()) {
            throw new ApiException(HttpStatus.CONFLICT, "CASE_OPEN", "We are still looking at one of your trips; try again later");
        }
    }
}
