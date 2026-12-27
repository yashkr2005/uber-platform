package com.uber.safety;

import com.uber.common.web.ApiException;
import com.uber.routing.GeoPoint;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** "Is everything all right?", and the button for help. */
@RestController
class SafetyController {

    enum Answer { OK, HELP }

    /** @param lat lng where the phone is, for HELP; both or none. The app sends the call also if it does not know. */
    record RideCheckRequest(@NotNull Answer answer, @DecimalMin("-90") @DecimalMax("90") Double lat, @DecimalMin("-180") @DecimalMax("180") Double lng) {
        /** Without the place. */
        @Override
        public String toString() {
            return "RideCheckRequest[" + answer + "]";
        }
    }

    private final SafetyCases cases;

    SafetyController(SafetyCases cases) {
        this.cases = cases;
    }

    /** OK: only from the rider. HELP: from either side, also when nobody has asked. */
    @PostMapping("/api/v1/trips/{id}/ride-check")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void answer(@AuthenticationPrincipal Jwt token, @PathVariable UUID id, @Valid @RequestBody RideCheckRequest request) {
        UUID user = UUID.fromString(token.getSubject());
        if (request.answer() == Answer.OK) {
            cases.allIsWell(id, user);
            return;
        }
        if ((request.lat() == null) != (request.lng() == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PLACE", "Send lat and lng, or neither");
        }
        cases.help(id, user, request.lat() == null ? null : new GeoPoint(request.lat(), request.lng()));
    }
}
