package com.uber.admin;

import com.uber.auth.crypto.PasswordHasher;
import com.uber.auth.crypto.PhoneNumbers;
import com.uber.auth.token.Sessions;
import com.uber.auth.user.Accounts.NewAccount;
import com.uber.auth.user.Accounts;
import com.uber.auth.user.Role;
import com.uber.auth.user.UserEntity;
import com.uber.auth.user.UserRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.UUID;

/** Creates admins and sets their password, for {@link CreateAdminCommand} only: no request leads here. */
@Component
class AdminAccounts {

    /** More than riders need (8): this account can take every driver off the road. */
    private static final int MIN_PASSWORD = 12;

    private final Accounts accounts;
    private final AuditLog audit;
    private final UserRepository users;
    private final PhoneNumbers phones;
    private final PasswordHasher passwords;
    private final Sessions sessions;
    private final TransactionTemplate transaction;

    AdminAccounts(Accounts accounts, AuditLog audit, UserRepository users, PhoneNumbers phones, PasswordHasher passwords, Sessions sessions,
                  PlatformTransactionManager transactions) {
        this.accounts = accounts;
        this.audit = audit;
        this.users = users;
        this.phones = phones;
        this.passwords = passwords;
        this.sessions = sessions;
        this.transaction = new TransactionTemplate(transactions);
    }

    /** Never turns an existing rider or driver into an admin: their phone number is refused (409). */
    UUID create(String phone, String email, String name, String password, String city) {
        if (name == null || name.isBlank() || name.length() > 120) {
            throw new IllegalArgumentException("a name is needed (at most 120 characters)");
        }
        checkPassword(password);
        if (city == null || !city.matches("[A-Za-z][A-Za-z0-9_]{1,31}")) {
            throw new IllegalArgumentException("a city code is needed, such as BLR");
        }
        return accounts.create(new NewAccount(phone, email, name, password, city), Role.ADMIN, () -> { },
                user -> audit.record(null, "ADMIN_CREATE", "USER", user.getId(), Map.of())).getId();
    }

    /**
     * For an admin who has forgotten it. There is no request for that: a code to the phone would
     * be enough to get in, and the phone is already the second factor.
     */
    UUID resetPassword(String phone, String password) {
        checkPassword(password);
        UserEntity admin = users.findByPhoneHashAndDeletedAtIsNull(phones.hash(Accounts.normalizedPhone(phone)))
                .filter(user -> user.getRole() == Role.ADMIN && user.isActive())
                .orElseThrow(() -> new IllegalArgumentException("there is no active admin with this phone number"));
        String hash = passwords.hash(password);
        Sessions.Ended ended = transaction.execute(status -> {
            audit.record(null, "ADMIN_PASSWORD_RESET", "USER", admin.getId(), Map.of());
            return accounts.setPassword(admin.getId(), null, hash, Sessions.Why.PASSWORD_RESET).orElseThrow();
        });
        sessions.announce(ended);
        return admin.getId();
    }

    private static void checkPassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD || password.length() > 128) {
            throw new IllegalArgumentException("the password needs " + MIN_PASSWORD + " to 128 characters");
        }
    }
}
