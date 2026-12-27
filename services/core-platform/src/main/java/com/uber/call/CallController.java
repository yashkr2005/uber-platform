package com.uber.call;

import com.uber.auth.user.Accounts;
import com.uber.common.web.ApiException;
import com.uber.trip.Trip;
import com.uber.trip.Trips;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.UUID;

/**
 * "Call my driver", "call my rider": a number that leads to the other one for a few
 * minutes. Real numbers never leave the server. From the moment a driver has accepted
 * until the ride is over; the line then ends by itself.
 */
@RestController
class CallController {

    private static final Logger log = LoggerFactory.getLogger(CallController.class);

    private final Trips trips;
    private final Accounts accounts;
    private final NumberMasking numbers;
    private final Duration validFor;
    private final MeterRegistry meters;

    CallController(Trips trips, Accounts accounts, NumberMasking numbers, @Value("${uber.calls.valid-for}") Duration validFor, MeterRegistry meters) {
        this.trips = trips;
        this.accounts = accounts;
        this.numbers = numbers;
        this.validFor = validFor;
        this.meters = meters;
        meters.counter("calls.lines", "result", "ok");
        meters.counter("calls.lines", "result", "failed");
    }

    /** @throws ApiException 404 for a trip of others, 409 when there is nobody to call, or not any more */
    @PostMapping("/api/v1/trips/{id}/call")
    NumberMasking.Line call(@AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
        Trip trip = trips.get(id, UUID.fromString(token.getSubject()));
        if (trip.driverId() == null || trip.completedAt() != null || trip.cancelledAt() != null) {
            throw new ApiException(HttpStatus.CONFLICT, "NOBODY_TO_CALL", "Calls are possible from the moment a driver has accepted until the ride is over");
        }
        String rider = phone(trip.riderId());
        String driver = phone(trip.driverId());
        try {
            NumberMasking.Line line = numbers.connect(id, rider, driver, validFor);
            meters.counter("calls.lines", "result", "ok").increment();
            return line;
        } catch (RuntimeException e) {
            meters.counter("calls.lines", "result", "failed").increment();
            log.atWarn().addKeyValue("trip_id", id).addKeyValue("error", e.getClass().getSimpleName()).log("no_line_for_a_call");   // the message could hold a number
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "CALLS_UNAVAILABLE", "Calls are not possible right now");
        }
    }

    private String phone(UUID userId) {
        return accounts.reachable(userId).orElseThrow().phone();
    }
}
