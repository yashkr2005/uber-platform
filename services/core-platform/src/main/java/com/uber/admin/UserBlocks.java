package com.uber.admin;

import com.uber.auth.crypto.PhoneNumbers;
import com.uber.auth.token.Sessions;
import com.uber.auth.user.Accounts;
import com.uber.auth.user.Role;
import com.uber.auth.user.UserEntity;
import com.uber.auth.user.UserProfiles;
import com.uber.auth.user.UserRepository;
import com.uber.common.web.ApiException;
import com.uber.trip.Trips;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.UUID;

/**
 * Blocks riders and admins, and lets them in again. A blocked user is logged out on
 * every phone at once and cannot log in. Drivers are suspended instead ({@link
 * DriverReviews}): they may still log in and read why.
 */
@Service
public class UserBlocks {

    private static final Logger log = LoggerFactory.getLogger(UserBlocks.class);

    private final UserRepository users;
    private final PhoneNumbers hasher;
    private final Trips trips;
    private final Sessions sessions;
    private final UserProfiles profiles;
    private final AuditLog audit;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    public UserBlocks(UserRepository users, PhoneNumbers hasher, Trips trips, Sessions sessions, UserProfiles profiles, AuditLog audit,
                      JdbcClient jdbc, PlatformTransactionManager transactions) {
        this.users = users;
        this.hasher = hasher;
        this.trips = trips;
        this.sessions = sessions;
        this.profiles = profiles;
        this.audit = audit;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
    }

    public UserEntity get(UUID id) {
        return users.findByIdAndDeletedAtIsNull(id).orElseThrow(UserBlocks::unknown);
    }

    /** Support knows the phone number of whoever calls, not the ID. */
    public UserEntity byPhone(String phone) {
        return users.findByPhoneHashAndDeletedAtIsNull(hasher.hash(Accounts.normalizedPhone(phone))).orElseThrow(UserBlocks::unknown);
    }

    public UserEntity block(UUID adminId, UUID userId, String reason) {
        UserEntity user = get(userId);
        if (userId.equals(adminId)) {
            throw new ApiException(HttpStatus.CONFLICT, "OWN_ACCOUNT", "Another admin has to do this");
        }
        if (user.getRole() == Role.DRIVER) {
            throw new ApiException(HttpStatus.CONFLICT, "SUSPEND_DRIVERS", "Drivers are suspended: POST /api/v1/admin/drivers/{id}/decisions");
        }
        Sessions.Ended ended = transaction.execute(status -> {
            // Locks the row as a booking does (Bookings): a rider with a trip is never blocked in the middle of it.
            jdbc.sql("SELECT id FROM users WHERE id = :id FOR UPDATE").param("id", userId).query(UUID.class).single();
            if (trips.current(userId).isPresent()) {
                throw new ApiException(HttpStatus.CONFLICT, "TRIP_NOT_OVER", "End the trip first: POST /api/v1/admin/trips/{id}/end");
            }
            return set(adminId, userId, false, reason) ? sessions.end(userId, Sessions.Why.BLOCKED) : null;
        });
        if (ended != null) {
            sessions.announce(ended);
        }
        return after(adminId, userId, "user_blocked");
    }

    public UserEntity unblock(UUID adminId, UUID userId, String reason) {
        get(userId);
        transaction.executeWithoutResult(status -> set(adminId, userId, true, reason));
        return after(adminId, userId, "user_unblocked");
    }

    /** @return false: it was so already. Then there is nothing to note either. */
    private boolean set(UUID adminId, UUID userId, boolean active, String reason) {
        int changed = jdbc.sql("""
                        UPDATE users SET is_active = :active, version = version + 1
                        WHERE id = :id AND deleted_at IS NULL AND is_active <> :active""")
                .param("active", active).param("id", userId).update();
        if (changed == 1) {
            audit.record(adminId, active ? "USER_UNBLOCK" : "USER_BLOCK", "USER", userId, Map.of("reason", reason.strip()));
        }
        return changed == 1;
    }

    private UserEntity after(UUID adminId, UUID userId, String event) {
        profiles.forget(userId);
        log.atInfo().addKeyValue("admin_id", adminId).addKeyValue("user_id", userId).log(event);
        return get(userId);
    }

    private static ApiException unknown() {
        return new ApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "No such user");
    }
}
