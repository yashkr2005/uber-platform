package com.uber.admin;

import com.uber.admin.DriverReviews.Action;
import com.uber.admin.DriverReviews.Decision;
import com.uber.driver.Driver;
import com.uber.driver.Drivers;
import com.uber.driver.KycStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** The ops app: look at drivers and decide about them. Admins only (SecurityConfig and AdminAccess). */
@RestController
@RequestMapping("/api/v1/admin/drivers")
public class AdminDriverController {

    private static final Logger log = LoggerFactory.getLogger(AdminDriverController.class);
    private static final UUID START = new UUID(0, 0);

    private final Drivers drivers;
    private final DriverReviews reviews;
    private final AuditLog audit;

    public AdminDriverController(Drivers drivers, DriverReviews reviews, AuditLog audit) {
        this.drivers = drivers;
        this.reviews = reviews;
        this.audit = audit;
    }

    /** @param next give it as "after" for the next page; null on the last one */
    public record DriverPage(List<Driver> drivers, UUID next) {
    }

    public record DriverDetails(Driver driver, List<AuditLog.Entry> history) {
    }

    public record DecisionRequest(
            @NotNull Action action,
            @NotNull @PositiveOrZero Long version,
            @Size(max = 500) @Pattern(regexp = "[^\\p{Cntrl}]*", message = "must not contain control characters") String reason,
            @Size(max = 32) String licenseNumber) {
        /** Without the licence number. */
        @Override
        public String toString() {
            return "DecisionRequest{action=" + action + ", version=" + version + "}";
        }
    }

    /** The review queue is status=PENDING, oldest first. */
    @GetMapping
    public DriverPage list(@RequestParam @Pattern(regexp = "[A-Z][A-Z0-9_]{1,31}") String city,
                           @RequestParam(defaultValue = "PENDING") KycStatus status,
                           @RequestParam(required = false) UUID after,
                           @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        List<Driver> page = drivers.page(city, status, after == null ? START : after, limit);
        return new DriverPage(page, page.size() < limit ? null : page.getLast().driverId());
    }

    @GetMapping("/{id}")
    public DriverDetails details(@AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
        Driver driver = drivers.get(id);
        log.atInfo().addKeyValue("admin_id", token.getSubject()).addKeyValue("driver_id", id).log("driver_viewed_by_admin");
        return new DriverDetails(driver, audit.about(id, 50));
    }

    @PostMapping("/{id}/decisions")
    public DriverDetails decide(@AuthenticationPrincipal Jwt token, @PathVariable UUID id, @Valid @RequestBody DecisionRequest request) {
        Driver driver = reviews.decide(UUID.fromString(token.getSubject()), id,
                new Decision(request.action(), request.version(), request.reason(), request.licenseNumber()));
        return new DriverDetails(driver, audit.about(id, 50));
    }
}
