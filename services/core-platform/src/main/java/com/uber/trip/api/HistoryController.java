package com.uber.trip.api;

import com.uber.trip.Party;
import com.uber.trip.Ratings;
import com.uber.trip.TripHistory;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** What was: past trips, and the stars for them. */
@RestController
public class HistoryController {

    private final TripHistory history;
    private final Ratings ratings;

    public HistoryController(TripHistory history, Ratings ratings) {
        this.history = history;
        this.ratings = ratings;
    }

    /** For a rider the trips they took, for a driver those they drove: the role is in the token. */
    @GetMapping("/api/v1/me/trips")
    public TripHistory.Page trips(@AuthenticationPrincipal Jwt token, @RequestParam(required = false) UUID after,
                                  @RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit) {
        return history.page(id(token), "DRIVER".equals(token.getClaimAsString("role")) ? Party.DRIVER : Party.RIDER, after, limit);
    }

    public record RatingRequest(@NotNull @Min(1) @Max(5) Integer stars) {
    }

    @PostMapping("/api/v1/trips/{id}/rating")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void rate(@AuthenticationPrincipal Jwt token, @PathVariable UUID id, @Valid @RequestBody RatingRequest request) {
        ratings.rate(id, id(token), request.stars());
    }

    private static UUID id(Jwt token) {
        return UUID.fromString(token.getSubject());
    }
}
