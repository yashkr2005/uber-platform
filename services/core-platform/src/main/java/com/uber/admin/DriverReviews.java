package com.uber.admin;

import com.uber.auth.crypto.PhoneNumbers;
import com.uber.auth.token.Sessions;
import com.uber.common.web.ApiException;
import com.uber.driver.Application;
import com.uber.driver.Driver;
import com.uber.driver.DriverPresence;
import com.uber.driver.Drivers;
import com.uber.driver.KycStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static com.uber.driver.KycStatus.APPROVED;
import static com.uber.driver.KycStatus.PENDING;
import static com.uber.driver.KycStatus.REJECTED;
import static com.uber.driver.KycStatus.SUSPENDED;
import static com.uber.driver.KycStatus.UNDER_REVIEW;

/**
 * The decisions of ops about drivers: review, approve, refuse, suspend and let
 * back in. Each is one UPDATE plus its entry in the audit log, in one
 * transaction.
 */
@Service
public class DriverReviews {

    private static final Logger log = LoggerFactory.getLogger(DriverReviews.class);

    /** What an admin can do, from which states, and where it leads. */
    public enum Action {
        START_REVIEW(Set.of(PENDING, REJECTED), UNDER_REVIEW, false),
        /** Only after a review, and only with the licence number read from the document. */
        APPROVE(Set.of(UNDER_REVIEW), APPROVED, false),
        REJECT(Set.of(PENDING, UNDER_REVIEW), REJECTED, true),
        /** Takes the driver off the road at once. */
        SUSPEND(Set.of(APPROVED), SUSPENDED, true),
        REINSTATE(Set.of(SUSPENDED), APPROVED, true);

        final Set<KycStatus> from;
        final KycStatus to;
        final boolean needsReason;

        Action(Set<KycStatus> from, KycStatus to, boolean needsReason) {
            this.from = from;
            this.to = to;
            this.needsReason = needsReason;
        }
    }

    /**
     * @param version       of the driver the admin was looking at
     * @param licenseNumber for APPROVE: as printed on the licence
     */
    public record Decision(Action action, long version, String reason, String licenseNumber) {
    }

    private final JdbcClient jdbc;
    private final Drivers drivers;
    private final DriverPresence presence;
    private final AuditLog audit;
    private final Sessions sessions;
    private final PhoneNumbers hasher;
    private final MeterRegistry meters;
    private final TransactionTemplate transaction;

    public DriverReviews(JdbcClient jdbc, Drivers drivers, DriverPresence presence, AuditLog audit, Sessions sessions,
                         PhoneNumbers hasher, MeterRegistry meters, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.drivers = drivers;
        this.presence = presence;
        this.audit = audit;
        this.sessions = sessions;
        this.hasher = hasher;
        this.meters = meters;
        this.transaction = new TransactionTemplate(transactions);
        for (Action action : Action.values()) {
            decisions(action);   // all of them from the start: a graph shows 0, not a gap
        }
    }

    private Counter decisions(Action action) {
        return meters.counter("driver.kyc.decisions", "action", action.name().toLowerCase(Locale.ROOT));
    }

    public Driver decide(UUID adminId, UUID driverId, Decision decision) {
        Action action = decision.action();
        if (action.needsReason && (decision.reason() == null || decision.reason().isBlank())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "REASON_REQUIRED", "This decision needs a reason; the driver sees it");
        }
        AtomicReference<Sessions.Ended> ended = new AtomicReference<>();
        Driver after = transaction.execute(status -> {
            Driver changed = change(adminId, driverId, decision);
            if (action == Action.SUSPEND) {
                ended.set(sessions.end(driverId, Sessions.Why.SUSPENDED));
            }
            return changed;
        });
        if (action == Action.SUSPEND) {
            presence.sync(driverId);   // off the map now, not at the next renewal
            sessions.announce(ended.get());   // and off every phone; after logging in again, the app shows why
        }
        decisions(action).increment();
        log.atInfo().addKeyValue("admin_id", adminId).addKeyValue("driver_id", driverId).addKeyValue("action", action)
                .log("driver_kyc_decided");
        return after;
    }

    private Driver change(UUID adminId, UUID driverId, Decision decision) {
        Action action = decision.action();
        Driver before = drivers.get(driverId);
        if (before.version() != decision.version()) {
            throw changed();
        }
        if (!action.from.contains(before.kycStatus())) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    action + " is not possible for a driver who is " + before.kycStatus());
        }
        if (action == Action.SUSPEND && before.onTrip()) {
            throw new ApiException(HttpStatus.CONFLICT, "DRIVER_ON_TRIP", "The driver has a rider in the car; suspend after the trip");
        }
        if (action == Action.APPROVE) {
            checkLicense(driverId, decision.licenseNumber());
        }
        // Again everything the decision was based on: somebody else may have been faster since the SELECT.
        // A suspended driver goes offline in the same statement (chk_drivers_online_requires_kyc).
        int updated;
        try {
            updated = jdbc.sql("""
                            UPDATE drivers
                            SET kyc_status = :to, kyc_reason = :reason, version = version + 1,
                                current_status = CASE WHEN :to = 'APPROVED' THEN current_status ELSE 'OFFLINE' END
                            WHERE driver_id = :id AND version = :version""")
                    .param("to", action.to.name())
                    .param("reason", action.to == REJECTED || action.to == SUSPENDED ? decision.reason().strip() : null)
                    .param("id", driverId).param("version", decision.version())
                    .update();
        } catch (DuplicateKeyException e) {
            // A refused application is opened again, but its car or licence belongs to somebody else by now.
            throw Drivers.alreadyRegistered();
        }
        if (updated == 0) {
            throw changed();
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("from", before.kycStatus());
        details.put("to", action.to);
        if (decision.reason() != null && !decision.reason().isBlank()) {
            details.put("reason", decision.reason().strip());
        }
        audit.record(adminId, "DRIVER_" + action, "DRIVER", driverId, details);
        return drivers.get(driverId);
    }

    /**
     * The number the driver typed in is known only as a hash. The admin types
     * the number from the document; only if both are the same, somebody has really
     * looked at it, and at the right one.
     */
    private void checkLicense(UUID driverId, String licenseNumber) {
        if (licenseNumber == null || licenseNumber.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "LICENSE_NUMBER_REQUIRED", "Enter the number printed on the licence");
        }
        String expected = jdbc.sql("SELECT license_number_hash FROM drivers WHERE driver_id = :id")
                .param("id", driverId).query(String.class).single();
        if (!expected.equals(Application.licenseHash(licenseNumber, hasher))) {
            throw new ApiException(HttpStatus.CONFLICT, "LICENSE_MISMATCH", "This is not the licence number the driver applied with");
        }
    }

    private static ApiException changed() {
        return new ApiException(HttpStatus.CONFLICT, "DRIVER_CHANGED", "The driver was changed meanwhile; load it again");
    }
}
