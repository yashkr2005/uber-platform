package com.uber.admin;

import com.uber.auth.user.Accounts;
import com.uber.auth.user.Accounts.NewAccount;
import com.uber.auth.user.Role;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

/** Creates admins, for {@link CreateAdminCommand} only: no request leads here. */
@Component
class AdminAccounts {

    /** More than riders need (8): this account can take every driver off the road. */
    private static final int MIN_PASSWORD = 12;

    private final Accounts accounts;
    private final AuditLog audit;

    AdminAccounts(Accounts accounts, AuditLog audit) {
        this.accounts = accounts;
        this.audit = audit;
    }

    /** Never turns an existing rider or driver into an admin: their phone number is refused (409). */
    UUID create(String phone, String name, String password, String city) {
        if (name == null || name.isBlank() || name.length() > 120) {
            throw new IllegalArgumentException("a name is needed (at most 120 characters)");
        }
        if (password == null || password.length() < MIN_PASSWORD || password.length() > 128) {
            throw new IllegalArgumentException("the password needs " + MIN_PASSWORD + " to 128 characters");
        }
        if (city == null || !city.matches("[A-Za-z][A-Za-z0-9_]{1,31}")) {
            throw new IllegalArgumentException("a city code is needed, such as BLR");
        }
        return accounts.create(new NewAccount(phone, name, password, city), Role.ADMIN, () -> { },
                user -> audit.record(null, "ADMIN_CREATE", "USER", user.getId(), Map.of())).getId();
    }
}
