package com.uber.admin;

import com.uber.common.web.ApiException;
import com.uber.trip.CancelReason;
import com.uber.trip.Party;
import com.uber.trip.Trip;
import com.uber.trip.TripStatus;
import com.uber.trip.Trips;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Support ends a trip that is stuck. A driver's phone that breaks during a ride can
 * never complete it, and without this the rider could never book again: one active
 * trip per person.
 */
@RestController
public class AdminTripController {

    private final Trips trips;
    private final AuditLog audit;

    public AdminTripController(Trips trips, AuditLog audit) {
        this.trips = trips;
        this.audit = audit;
    }

    /** What the trip was. CANCELLED: the rider pays nothing. COMPLETED: they have arrived and pay the price as always, and the driver earns it. */
    public enum Outcome { CANCELLED, COMPLETED }

    /** @param outcome left out: CANCELLED */
    public record EndRequest(Outcome outcome, @NotBlank @Size(max = 500) @Pattern(regexp = "[^\\p{Cntrl}]*", message = "must not contain control characters") String note) {
    }

    /** Without places, people and price: support needs to know that it has worked. */
    public record EndedTrip(UUID tripId, TripStatus status, Party cancelledBy, CancelReason cancellationReason) {
    }

    /** Only a ride that has started can be completed (409). Whoever does it and why goes into the audit log, in the same transaction. A trip that has ended stays as it is. */
    @PostMapping("/api/v1/admin/trips/{id}/end")
    public EndedTrip end(@AuthenticationPrincipal Jwt token, @PathVariable UUID id, @Valid @RequestBody EndRequest request) {
        boolean completed = request.outcome() == Outcome.COMPLETED;
        Consumer<Trip> note = before -> audit.record(UUID.fromString(token.getSubject()), "TRIP_ENDED", "TRIP", id,
                Map.of("from", before.status(), "to", completed ? TripStatus.COMPLETED : TripStatus.CANCELLED, "note", request.note().strip()));
        Trip trip = (completed ? trips.completeBySystem(id, note) : trips.cancelBySystem(id, CancelReason.ENDED_BY_SUPPORT, note))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TRIP_NOT_FOUND", "No such trip"));
        return new EndedTrip(trip.tripId(), trip.status(), trip.cancelledBy(), trip.cancellationReason());
    }
}
