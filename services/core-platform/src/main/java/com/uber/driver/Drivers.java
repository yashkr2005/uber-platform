package com.uber.driver;

import com.uber.auth.user.AccountEnd;
import com.uber.auth.user.Role;
import com.uber.auth.user.UserEntity;
import com.uber.common.web.ApiException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.IntSupplier;

/**
 * What a driver can do with their own profile: apply, correct the application,
 * go online and offline.
 *
 * <p>Every change is one UPDATE that names the state it expects in its WHERE.
 * Reading first and writing later would let two requests at the same moment
 * both see "approved, offline": here the database lets one of them through. The
 * CHECK chk_drivers_online_requires_kyc stands behind all of it.
 */
@Service
public class Drivers implements AccountEnd {

    private final JdbcClient jdbc;
    private final DriverPresence presence;
    private final ApplicationEventPublisher events;

    public Drivers(JdbcClient jdbc, DriverPresence presence, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.presence = presence;
        this.events = events;
    }

    public Optional<Driver> find(UUID id) {
        return jdbc.sql("SELECT " + Driver.COLUMNS + " FROM drivers d JOIN users u ON u.id = d.driver_id WHERE d.driver_id = :id")
                .param("id", id).query(Driver.class).optional();
    }

    public Driver get(UUID id) {
        return find(id).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "DRIVER_NOT_FOUND", "No such driver"));
    }

    /** For ops: a page of a city's drivers in one state, in the order of sign-up, after the given driver. */
    public List<Driver> page(String cityId, KycStatus status, UUID after, int limit) {
        return jdbc.sql("SELECT " + Driver.COLUMNS + """
                         FROM drivers d JOIN users u ON u.id = d.driver_id
                        WHERE d.city_id = :city AND d.kyc_status = :status AND d.driver_id > :after
                        ORDER BY d.driver_id LIMIT :limit""")
                .param("city", cityId).param("status", status.name()).param("after", after).param("limit", limit)
                .query(Driver.class).list();
    }

    /** The profile of a new account; runs in the transaction that creates the account. */
    public void apply(UUID id, String cityId, Application application) {
        unlessTaken(() -> jdbc.sql("""
                        INSERT INTO drivers (driver_id, city_id, vehicle_tier, vehicle_plate, vehicle_model, license_number_hash)
                        VALUES (:id, :city, :tier, :plate, :model, :license)""")
                .param("id", id).param("city", cityId)
                .param("tier", application.tier()).param("plate", application.plate())
                .param("model", application.model()).param("license", application.licenseHash())
                .update());
    }

    /**
     * Corrects an application that waits or was refused; it then waits (again). Or tells us of a new car or a renewed licence:
     * then an approved driver waits for a review like the first time, because the plate is what a rider checks before getting in.
     * Not while somebody is reviewing it: the papers must not change under their eyes.
     */
    public Driver correct(UUID id, Application application) {
        int changed = unlessTaken(() -> jdbc.sql("""
                        UPDATE drivers
                        SET vehicle_tier = :tier, vehicle_plate = :plate, vehicle_model = :model, license_number_hash = :license,
                            kyc_status = 'PENDING', kyc_reason = NULL, version = version + 1
                        WHERE driver_id = :id AND (kyc_status IN ('PENDING', 'REJECTED') OR kyc_status = 'APPROVED' AND current_status = 'OFFLINE')""")
                .param("id", id)
                .param("tier", application.tier()).param("plate", application.plate())
                .param("model", application.model()).param("license", application.licenseHash())
                .update());
        Driver driver = get(id);
        if (changed == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "APPLICATION_NOT_EDITABLE",
                    "The application can be changed while it waits for a review, after it was refused, and by an approved driver who is offline");
        }
        return driver;
    }

    /**
     * Idempotent: a tap that is sent twice changes nothing the second time. The
     * answer is the state right now, which may already be the result of a later tap.
     */
    public Driver goOnline(UUID id) {
        int changed = jdbc.sql("""
                        UPDATE drivers d
                        SET current_status = 'AVAILABLE', version = d.version + 1
                        FROM users u
                        WHERE d.driver_id = :id AND d.kyc_status = 'APPROVED' AND d.current_status = 'OFFLINE'
                          AND u.id = d.driver_id AND u.is_active AND u.deleted_at IS NULL""")
                .param("id", id).update();
        Driver driver = get(id);
        if (changed == 0 && !driver.online()) {
            // Not allowed, or allowed but somebody tapped "offline" since the UPDATE: only the first is an error.
            refuseUnlessAllowed(driver);
        }
        presence.sync(id);
        return driver;
    }

    private void refuseUnlessAllowed(Driver driver) {
        String why = switch (driver.kycStatus()) {
            case PENDING, UNDER_REVIEW -> "Your application has not been approved yet";
            case REJECTED -> "Your application was refused; see the reason in your profile";
            case SUSPENDED -> "Your account is suspended; see the reason in your profile";
            case APPROVED -> jdbc.sql("SELECT is_active AND deleted_at IS NULL FROM users WHERE id = :id")
                    .param("id", driver.driverId()).query(Boolean.class).single() ? null : "Your account is not active";
        };
        if (why != null) {
            throw new ApiException(HttpStatus.FORBIDDEN, "DRIVER_NOT_APPROVED", why);
        }
    }

    public Driver goOffline(UUID id) {
        jdbc.sql("""
                        UPDATE drivers SET current_status = 'OFFLINE', version = version + 1
                        WHERE driver_id = :id AND current_status = 'AVAILABLE'""")
                .param("id", id).update();
        Driver driver = get(id);
        if (driver.onTrip()) {
            throw new ApiException(HttpStatus.CONFLICT, "DRIVER_ON_TRIP", "Finish the trip first");
        }
        offTheRoad(id);
        return driver;
    }

    /** After the change was saved: no new offers, and nobody waits for the answer to the one that is open. */
    public void offTheRoad(UUID id) {
        presence.sync(id);
        events.publishEvent(new DriverOffRoad(id));
    }

    /**
     * The car and the licence become free for a new account, and leave the table. Not those
     * of a suspended driver: deleting the account must not be a way around the suspension.
     */
    @Override
    public void accountEnds(UserEntity user) {
        int changed = jdbc.sql("""
                        UPDATE drivers
                        SET current_status = 'OFFLINE', version = version + 1,
                            kyc_status = CASE WHEN kyc_status = 'SUSPENDED' THEN kyc_status ELSE 'REJECTED' END,
                            kyc_reason = CASE WHEN kyc_status = 'SUSPENDED' THEN kyc_reason ELSE 'Account deleted' END,
                            vehicle_plate = CASE WHEN kyc_status = 'SUSPENDED' THEN vehicle_plate ELSE 'DELETED' END,
                            vehicle_model = CASE WHEN kyc_status = 'SUSPENDED' THEN vehicle_model ELSE 'deleted' END,
                            license_number_hash = CASE WHEN kyc_status = 'SUSPENDED' THEN license_number_hash
                                                       ELSE encode(sha256(gen_random_uuid()::text::bytea), 'hex') END
                        WHERE driver_id = :id AND current_status <> 'ON_TRIP'""")
                .param("id", user.getId()).update();
        if (changed == 0 && user.getRole() == Role.DRIVER) {   // accepted a trip a moment ago
            throw new ApiException(HttpStatus.CONFLICT, "DRIVER_ON_TRIP", "Finish the trip first");
        }
    }

    @Override
    public void accountEnded(UserEntity user) {
        if (user.getRole() == Role.DRIVER) {
            offTheRoad(user.getId());
        }
    }

    /**
     * One answer for the plate and the licence: whoever tries out licence numbers
     * must not learn which of them belong to a driver.
     */
    private static int unlessTaken(IntSupplier write) {
        try {
            return write.getAsInt();
        } catch (DataIntegrityViolationException e) {
            String message = String.valueOf(e.getMostSpecificCause().getMessage());
            if (message.contains("uq_drivers_vehicle_plate") || message.contains("uq_drivers_license_number_hash")) {
                throw alreadyRegistered();
            }
            throw e;
        }
    }

    public static ApiException alreadyRegistered() {
        return new ApiException(HttpStatus.CONFLICT, "ALREADY_REGISTERED",
                "This vehicle or licence belongs to another application; contact support if it is yours");
    }
}
