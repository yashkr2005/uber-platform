package com.uber.auth.user;

import com.uber.auth.crypto.EmailAddresses;
import com.uber.auth.crypto.PasswordHasher;
import com.uber.auth.crypto.PhoneNumbers;
import com.uber.auth.crypto.PiiCipher;
import com.uber.auth.token.Sessions;
import com.uber.common.id.UuidV7;
import com.uber.common.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Types;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Creates accounts: riders and drivers when they sign up, admins by a command on the
 * server. And the only place that turns the stored phone number and address back into text.
 */
@Component
public class Accounts {

    private static final Logger log = LoggerFactory.getLogger(Accounts.class);
    private final UserRepository users;
    private final PhoneNumbers phones;
    private final EmailAddresses emails;
    private final PiiCipher pii;
    private final PasswordHasher passwords;
    private final UserIdBloomFilter bloom;
    private final JdbcClient jdbc;
    private final Sessions sessions;
    private final TransactionTemplate transaction;

    public Accounts(UserRepository users, PhoneNumbers phones, EmailAddresses emails, PiiCipher pii, PasswordHasher passwords,
                    UserIdBloomFilter bloom, JdbcClient jdbc, Sessions sessions, PlatformTransactionManager transactions) {
        this.users = users;
        this.phones = phones;
        this.emails = emails;
        this.pii = pii;
        this.passwords = passwords;
        this.bloom = bloom;
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.transaction = new TransactionTemplate(transactions);
    }

    /** @param email may be null */
    public record NewAccount(String phone, String email, String fullName, String password, String cityId) {
        /** Without the phone number, the address, the name and the password. */
        @Override
        public String toString() {
            return "NewAccount{cityId=" + cityId + "}";
        }
    }

    /** Where somebody can be reached. @param email null: none given */
    public record Contact(String phone, String email) {
        @Override
        public String toString() {
            return "Contact{}";
        }
    }

    /**
     * Signs up somebody who does not exist, and takes it back, before the pod gets requests.
     * The first sign-up loads hundreds of classes: it took over 3 s, Envoy gave up after
     * 2.5 s, and the rider saw an error although the account was there.
     */
    @EventListener(ApplicationStartedEvent.class)
    void warmUp() {
        try {
            UUID nobody = UuidV7.next();
            String hash = phones.hash(nobody.toString());
            users.existsByPhoneHashAndDeletedAtIsNull(hash);
            users.existsByEmailHashAndDeletedAtIsNull(hash);
            String passwordHash = passwords.hash(hash);
            passwords.matches(hash, passwordHash);
            transaction.executeWithoutResult(status -> {
                status.setRollbackOnly();
                users.saveAndFlush(UserEntity.create(nobody, Role.RIDER, hash, pii.encrypt(hash, nobody), null, null, PiiCipher.KEY_VERSION,
                        "Nobody", passwordHash, "BLR"));
            });
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("accounts_not_warmed_up");   // the pod starts all the same
        }
    }

    /**
     * @param lastCheck runs right before the account is saved; throws to stop
     * @param profile   saves what belongs to the account, in the same transaction:
     *                  a driver without a vehicle never exists
     * @throws ApiException 409 ACCOUNT_ALREADY_EXISTS: one live account per phone number, whatever its role;
     *                      409 EMAIL_ALREADY_USED: and one per e-mail address
     */
    public UserEntity create(NewAccount account, Role role, Runnable lastCheck, Consumer<UserEntity> profile) {
        String phone = normalizedPhone(account.phone());
        String phoneHash = phones.hash(phone);
        if (users.existsByPhoneHashAndDeletedAtIsNull(phoneHash)) {
            throw alreadyExists();
        }
        String email = account.email() == null ? null : EmailAddresses.normalized(account.email());
        String emailHash = email == null ? null : emails.hash(email);
        if (emailHash != null && users.existsByEmailHashAndDeletedAtIsNull(emailHash)) {
            throw emailTaken();
        }
        // Outside the transaction: ~50 ms of CPU must not hold one of the pool's 20 connections.
        String passwordHash = passwords.hash(account.password());
        lastCheck.run();

        UUID id = UuidV7.next();
        bloom.add(id);   // before the INSERT: a failed INSERT only leaves a harmless "maybe" in the filter
        UserEntity user = UserEntity.create(id, role, phoneHash, pii.encrypt(phone, id),
                emailHash, email == null ? null : pii.encrypt(email, id), PiiCipher.KEY_VERSION, account.fullName().strip(), passwordHash, account.cityId().toUpperCase(Locale.ROOT));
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
            throw emailTakenOr(e);
        }
        return user;
    }

    /**
     * A new password, and with it the end of all logins: whoever knew the old one is out.
     *
     * @param oldHash what the account had when the decision was made; null: whatever it has
     * @return empty when the account has changed meanwhile
     */
    public Optional<Sessions.Ended> setPassword(UUID id, String oldHash, String newHash, Sessions.Why why) {
        return transaction.execute(status -> {
            int changed = jdbc.sql("""
                            UPDATE users SET password_hash = :new
                            WHERE id = :id AND deleted_at IS NULL AND is_active AND password_hash = coalesce(:old, password_hash)""")
                    .param("new", newHash).param("id", id).param("old", oldHash, Types.VARCHAR).update();
            return changed == 0 ? Optional.empty() : Optional.of(sessions.end(id, why));
        });
    }

    /** For somebody who has to be called. */
    public record Reachable(String name, String phone) {
        @Override
        public String toString() {
            return "Reachable{}";
        }
    }

    /** Empty when the account was deleted. */
    public Optional<Reachable> reachable(UUID id) {
        return users.findByIdAndDeletedAtIsNull(id).map(user -> new Reachable(user.getFullName(), pii.decrypt(user.getPhoneEncrypted(), user.getId())));
    }

    public Contact contact(UserEntity user) {
        return new Contact(pii.decrypt(user.getPhoneEncrypted(), user.getId()),
                user.getEmailEncrypted() == null ? null : pii.decrypt(user.getEmailEncrypted(), user.getId()));
    }

    /**
     * Where to send the code for a new password: empty if no such account may set one that
     * way. Not for admins: whoever holds an admin's phone would get the password and the
     * second factor with it. For them there is a command on the server.
     */
    public Optional<Contact> contactForReset(String phoneHash) {
        return resettable(phoneHash).map(this::contact);
    }

    public Optional<UserEntity> resettable(String phoneHash) {
        return users.findByPhoneHashAndDeletedAtIsNull(phoneHash).filter(user -> user.isActive() && user.getRole() != Role.ADMIN);
    }

    /** What an UPDATE or INSERT of users has run into, as an answer. */
    public static RuntimeException emailTakenOr(DataIntegrityViolationException e) {
        return String.valueOf(e.getMostSpecificCause().getMessage()).contains("uq_users_email_hash_live") ? emailTaken() : e;
    }

    public static ApiException emailTaken() {
        return new ApiException(HttpStatus.CONFLICT, "EMAIL_ALREADY_USED", "Another account uses this e-mail address");
    }

    public static String normalizedPhone(String input) {
        return PhoneNumbers.normalize(input).orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST,
                "INVALID_PHONE", "Phone must be in international format with a leading +, e.g. +919876543210"));
    }

    private static ApiException alreadyExists() {
        return new ApiException(HttpStatus.CONFLICT, "ACCOUNT_ALREADY_EXISTS", "An account with this phone number already exists");
    }
}
