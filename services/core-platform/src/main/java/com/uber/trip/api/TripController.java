package com.uber.trip.api;

import com.uber.common.web.ApiException;
import com.uber.pricing.VehicleTier;
import com.uber.trip.Bookings;
import com.uber.trip.CancelReason;
import com.uber.trip.Trip;
import com.uber.trip.TripViews;
import com.uber.trip.TripViews.Current;
import com.uber.trip.TripViews.TripView;
import com.uber.trip.Trips;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Trips for the apps of riders and drivers. Who asks is in the token, never in the
 * request; which role may call what is in SecurityConfig, and which trip belongs to
 * whom is checked by {@link Trips} in every single call.
 */
@RestController
public class TripController {

    private static final String KEY = "[A-Za-z0-9_-]{16,64}";

    private final Bookings bookings;
    private final Trips trips;
    private final TripViews views;

    public TripController(Bookings bookings, Trips trips, TripViews views) {
        this.bookings = bookings;
        this.trips = trips;
        this.views = views;
    }

    public record BookingRequest(@NotBlank @Size(max = 2048) String quoteToken, @NotNull VehicleTier vehicleTier) {
    }

    public record StartRequest(@NotNull @Pattern(regexp = "[0-9]{4}", message = "must be 4 digits") String pin) {
        /** Without the PIN. */
        @Override
        public String toString() {
            return "StartRequest{}";
        }
    }

    public record CancelRequest(@NotNull CancelReason reason) {
    }

    /** 201 for a new trip, 200 when an earlier request with the same Idempotency-Key has created it. */
    @PostMapping("/api/v1/trips")
    public ResponseEntity<TripView> book(@AuthenticationPrincipal Jwt token, @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                         @Valid @RequestBody BookingRequest request) {
        if (key == null || !key.matches(KEY)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED",
                    "Send the header Idempotency-Key: 16 to 64 letters, digits, - or _, new for each booking, the same when you try again");
        }
        Bookings.Booked booked = bookings.book(id(token), key, request.quoteToken(), request.vehicleTier());
        return ResponseEntity.status(booked.created() ? HttpStatus.CREATED : HttpStatus.OK).body(views.of(booked.trip(), id(token)));
    }

    /** For an app that starts or comes back: the trip it is on, or the offer that waits for an answer. */
    @GetMapping("/api/v1/me/trip")
    public Current current(@AuthenticationPrincipal Jwt token) {
        return views.current(id(token));
    }

    @GetMapping("/api/v1/trips/{id}")
    public TripView trip(@AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
        return view(trips.get(id, id(token)), token);
    }

    @PostMapping("/api/v1/trips/{id}/cancel")
    public TripView cancel(@AuthenticationPrincipal Jwt token, @PathVariable UUID id, @Valid @RequestBody CancelRequest request) {
        return view(trips.cancel(id, id(token), request.reason()), token);
    }

    /** A new PIN for the ride, for the rider. */
    @PostMapping("/api/v1/trips/{id}/pin")
    public TripView renewPin(@AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
        return view(trips.renewPin(id, id(token)), token);
    }

    @PostMapping("/api/v1/driver/offers/{id}/accept")
    public TripView accept(@AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
        return view(trips.accept(id, id(token)), token);
    }

    @PostMapping("/api/v1/trips/{id}/arrive")
    public TripView arrive(@AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
        return view(trips.arrive(id, id(token)), token);
    }

    @PostMapping("/api/v1/trips/{id}/start")
    public TripView start(@AuthenticationPrincipal Jwt token, @PathVariable UUID id, @Valid @RequestBody StartRequest request) {
        return view(trips.start(id, id(token), request.pin()), token);
    }

    @PostMapping("/api/v1/trips/{id}/complete")
    public TripView complete(@AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
        return view(trips.complete(id, id(token)), token);
    }

    private TripView view(Trip trip, Jwt token) {
        return views.of(trip, id(token));
    }

    private static UUID id(Jwt token) {
        return UUID.fromString(token.getSubject());
    }
}
