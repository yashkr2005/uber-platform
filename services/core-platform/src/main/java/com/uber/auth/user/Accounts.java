package com.uber.auth.user;

import com.uber.auth.crypto.PasswordHasher;
import com.uber.auth.crypto.PhoneNumbers;
import com.uber.auth.crypto.PiiCipher;
import com.uber.common.id.UuidV7;
import com.uber.common.web.ApiException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

/** Creates accounts: riders and drivers when they sign up, admins by a command on the server. */
@Component
public class Accounts {

    private final UserRepository users;
    private final PhoneNumbers phones;
    private final PiiCipher pii;
    private final PasswordHasher passwords;
    private final UserIdBloomFilter bloom;
    private final TransactionTemplate transaction;

    public Accounts(UserRepository users, PhoneNumbers phones, PiiCipher pii, PasswordHasher passwords,
                    UserIdBloomFilter bloom, PlatformTransactionManager transactions) {
        this.users = users;
        this.phones = phones;
        this.pii = pii;
        this.passwords = passwords;
        this.bloom = bloom;
        this.transaction = new TransactionTemplate(transactions);
    }

    public record NewAccount(String phone, String fullName, String password, String cityId) {
        /** Without the phone number, the name and the password. */
        @Override
        public String toString() {
            return "NewAccount{cityId=" + cityId + "}";
        }
    }

    /**
     * @param lastCheck runs right before the account is saved; throws to stop
     * @param profile   saves what belongs to the account, in the same transaction:
     *                  a driver without a vehicle never exists
     * @throws ApiException 409 ACCOUNT_ALREADY_EXISTS: one live account per phone number, whatever its role
     */
    public UserEntity create(NewAccount account, Role role, Runnable lastCheck, Consumer<UserEntity> profile) {
        String phone = normalizedPhone(account.phone());
        String phoneHash = phones.hash(phone);
        if (users.existsByPhoneHashAndDeletedAtIsNull(phoneHash)) {
            throw alreadyExists();
        }
        // Outside the transaction: ~50 ms of CPU must not hold one of the pool's 20 connections.
        String passwordHash = passwords.hash(account.password());
        lastCheck.run();

        UUID id = UuidV7.next();
        bloom.add(id);   // before the INSERT: a failed INSERT only leaves a harmless "maybe" in the filter
        UserEntity user = UserEntity.create(id, role, phoneHash, pii.encrypt(phone, id), PiiCipher.KEY_VERSION,
                account.fullName().strip(), passwordHash, account.cityId().toUpperCase(Locale.ROOT));
        try {
            transaction.executeWithoutResult(status -> {
                users.saveAndFlush(user);
                profile.accept(user);
            });
        } catch (DataIntegrityViolationException e) {
            // Two sign-ups for one phone at the same moment: the unique index decides.
            if (String.valueOf(e.getMostSpecificCause().getMessage()).contains("uq_users_phone_hash_live")) {
                throw alreadyExists();
            }
            throw e;
        }
        return user;
    }

    public static String normalizedPhone(String input) {
        return PhoneNumbers.normalize(input).orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST,
                "INVALID_PHONE", "Phone must be in international format with a leading +, e.g. +919876543210"));
    }

    private static ApiException alreadyExists() {
        return new ApiException(HttpStatus.CONFLICT, "ACCOUNT_ALREADY_EXISTS", "An account with this phone number already exists");
    }
}
