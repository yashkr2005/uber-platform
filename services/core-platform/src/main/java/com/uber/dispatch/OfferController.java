package com.uber.dispatch;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** The driver says no to an offer. (Yes is a change of the trip: TripController.) */
@RestController
public class OfferController {

    private final Dispatcher dispatcher;

    public OfferController(Dispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    /** 204 also for an offer that is gone already: the driver does not want it, and does not have it. */
    @PostMapping("/api/v1/driver/offers/{id}/decline")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void decline(@AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
        dispatcher.decline(id, UUID.fromString(token.getSubject()));
    }
}
