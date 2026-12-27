package com.uber.safety;

import com.uber.admin.AuditLog;
import com.uber.auth.user.Accounts;
import com.uber.common.web.ApiException;
import com.uber.safety.SafetyCases.Case;
import com.uber.safety.SafetyCases.Outcome;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The people who look: what is waiting, whom to call, and what came of it. */
@RestController
class AdminSafetyController {

    private final SafetyCases cases;
    private final Accounts accounts;
    private final AuditLog audit;

    AdminSafetyController(SafetyCases cases, Accounts accounts, AuditLog audit) {
        this.cases = cases;
        this.accounts = accounts;
        this.audit = audit;
    }

    /** @param next send it as "after" for the following page; null: that was the last one */
    record Page(List<Case> cases, UUID next) {
    }

    @GetMapping("/api/v1/admin/safety/cases")
    Page waiting(@RequestParam(required = false) UUID after, @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        List<Case> page = cases.waiting(after, limit);
        return new Page(page, page.size() < limit ? null : page.getLast().caseId());
    }

    @GetMapping("/api/v1/admin/safety/cases/{id}")
    Case one(@PathVariable UUID id) {
        return cases.find(id);
    }

    record Person(String name, String phone) {
        @Override
        public String toString() {
            return "Person{}";
        }
    }

    record Contacts(Person rider, Person driver) {
    }

    /** Names and full numbers, to call them. POST, because it leaves a trace: who has looked at whom is in the audit log. */
    @PostMapping("/api/v1/admin/safety/cases/{id}/contacts")
    @Transactional
    Contacts contacts(@AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
        Case c = cases.find(id);
        audit.record(admin(token), "SAFETY_CONTACTS_SEEN", "SAFETY_CASE", id, Map.of("trip_id", c.tripId()));
        return new Contacts(person(c.riderId()), person(c.driverId()));
    }

    /** Somebody who has deleted the account since has no number any more. */
    private Person person(UUID userId) {
        return accounts.reachable(userId).map(p -> new Person(p.name(), p.phone())).orElse(null);
    }

    record CloseRequest(@NotNull Outcome outcome,
                        @NotBlank @Size(max = 500) @Pattern(regexp = "[^\\p{Cntrl}]*", message = "must not contain control characters") String note) {
    }

    @PostMapping("/api/v1/admin/safety/cases/{id}/close")
    Case close(@AuthenticationPrincipal Jwt token, @PathVariable UUID id, @Valid @RequestBody CloseRequest request) {
        if (request.outcome() == Outcome.RIDER_OK) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_OUTCOME", "Only the rider can say RIDER_OK; use FALSE_ALARM, HELPED or CONFIRMED");
        }
        return cases.close(id, admin(token), request.outcome(), c -> audit.record(admin(token), "SAFETY_CASE_CLOSED", "SAFETY_CASE", id,
                Map.of("trip_id", c.tripId(), "kind", c.kind(), "outcome", request.outcome(), "note", request.note().strip())));
    }

    private static UUID admin(Jwt token) {
        return UUID.fromString(token.getSubject());
    }
}
