package com.uber.auth.account;

import com.uber.auth.AuthService;
import com.uber.auth.api.AuthDtos.AuthResponse;
import com.uber.auth.crypto.EmailAddresses;
import com.uber.auth.crypto.PasswordHasher;
import com.uber.auth.crypto.PhoneNumbers;
import com.uber.auth.crypto.PiiCipher;
import com.uber.auth.message.Message;
import com.uber.auth.message.Message.Kind;
import com.uber.auth.message.MessageQueue;
import com.uber.auth.risk.PasswordCheck;
import com.uber.auth.token.Sessions;
import com.uber.auth.user.AccountEnd;
import com.uber.auth.user.Accounts;
import com.uber.auth.user.Accounts.Contact;
import com.uber.auth.user.Role;
import com.uber.auth.user.UserEntity;
import com.uber.auth.user.UserProfiles;
import com.uber.auth.user.UserRepository;
import com.uber.common.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What users can do with their own account. Everything that could take it away from them
 * asks for the password again: an unlocked phone that was left on a table must not be
 * enough. And afterwards a message goes to the phone and the mailbox.
 */
@Service
public class MyAccount {

    private static final Logger log = LoggerFactory.getLogger(MyAccount.class);

    /** Who asks: the password they typed, a CAPTCHA token if they needed one, and from where. */
    public record Asking(String password, String captchaToken, String clientAddress) {
        /** Without the password. */
        @Override
        public String toString() {
            return "Asking{}";
        }
    }

    /** @param phone and email are masked: enough to recognise them, useless for whoever has stolen the token */
    public record Me(UUID userId, String role, String fullName, String cityId, String phone, String email) {
    }

    private final UserRepository users;
    private final Accounts accounts;
    private final AuthService auth;
    private final PasswordCheck passwordCheck;
    private final PasswordHasher passwords;
    private final EmailAddresses emails;
    private final PiiCipher cipher;
    private final Sessions sessions;
    private final MessageQueue messages;
    private final UserProfiles profiles;
    private final List<AccountEnd> others;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    public MyAccount(UserRepository users, Accounts accounts, AuthService auth, PasswordCheck passwordCheck, PasswordHasher passwords,
                     EmailAddresses emails, PiiCipher cipher, Sessions sessions, MessageQueue messages, UserProfiles profiles,
                     List<AccountEnd> others, JdbcClient jdbc, PlatformTransactionManager transactions) {
        this.users = users;
        this.accounts = accounts;
        this.auth = auth;
        this.passwordCheck = passwordCheck;
        this.passwords = passwords;
        this.emails = emails;
        this.cipher = cipher;
        this.sessions = sessions;
        this.messages = messages;
        this.profiles = profiles;
        this.others = others;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
    }

    public Me show(UUID id) {
        UserEntity user = live(id);
        Contact contact = accounts.contact(user);
        return new Me(id, user.getRole().name(), user.getFullName(), user.getCityId(), PhoneNumbers.masked(contact.phone()),
                contact.email() == null ? null : EmailAddresses.masked(contact.email()));
    }

    /** Ends every login, also a thief's. The phone that asked goes on with the tokens in the answer. */
    public AuthResponse changePassword(UUID id, Asking asking, String newPassword) {
        UserEntity user = confirmed(id, asking);
        String hash = passwords.hash(newPassword);
        // Of two changes at the same moment, one wins; the other was made with a password that is no longer right.
        sessions.announce(accounts.setPassword(id, user.getPasswordHash(), hash, Sessions.Why.PASSWORD_CHANGED).orElseThrow(MyAccount::wrongPassword));
        tell(Kind.PASSWORD_CHANGED, accounts.contact(user));
        return auth.startSession(live(id));
    }

    public Me changeEmail(UUID id, Asking asking, String newEmail, String verificationToken) {
        String address = EmailAddresses.normalized(newEmail);
        UserEntity user = confirmed(id, asking);
        Contact before = accounts.contact(user);
        String hash = emails.hash(address);
        if (!address.equals(before.email()) && users.existsByEmailHashAndDeletedAtIsNull(hash)) {
            // Said before the proof is used up, but only to its owner.
            auth.consumeEmailProof(address, verificationToken);
            throw Accounts.emailTaken();
        }
        auth.consumeEmailProof(address, verificationToken);
        try {
            jdbc.sql("""
                            UPDATE users SET email_hash = :hash, email_encrypted = :sealed, version = version + 1
                            WHERE id = :id AND deleted_at IS NULL""")
                    .param("hash", hash).param("sealed", cipher.encrypt(address, id)).param("id", id).update();
        } catch (DataIntegrityViolationException e) {
            throw Accounts.emailTakenOr(e);
        }
        tell(Kind.EMAIL_CHANGED, before);   // to the old address: the owner may not know the new one
        return show(id);
    }

    /** "Log out everywhere", also here. */
    public void endSessions(UUID id) {
        sessions.announce(transaction.execute(status -> sessions.end(id, Sessions.Why.SIGNED_OUT)));
    }

    /**
     * Deletes the account. The row stays, because trips and payments refer to it, but without
     * anything about the person. Phone number and address are free for a new account.
     */
    public void delete(UUID id, Asking asking) {
        UserEntity user = confirmed(id, asking);
        if (user.getRole() == Role.ADMIN) {
            throw new ApiException(HttpStatus.CONFLICT, "ADMIN_ACCOUNT", "Another admin has to block this account");
        }
        Contact contact = accounts.contact(user);
        Sessions.Ended ended = transaction.execute(status -> {
            // A booking locks the same row (Bookings): either it comes first and is found below, or it finds no account.
            jdbc.sql("SELECT id FROM users WHERE id = :id AND deleted_at IS NULL FOR UPDATE").param("id", id).query(UUID.class)
                    .optional().orElseThrow(MyAccount::gone);
            others.forEach(other -> other.accountEnds(user));
            Sessions.Ended end = sessions.end(id, Sessions.Why.DELETED);
            jdbc.sql("""
                            UPDATE users SET deleted_at = now(), full_name = 'Deleted user', password_hash = 'deleted',
                                phone_hash = encode(sha256(gen_random_uuid()::text::bytea), 'hex'), phone_encrypted = :nothing,
                                email_hash = NULL, email_encrypted = NULL
                            WHERE id = :id""")
                    .param("nothing", PiiCipher.nothing()).param("id", id).update();
            return end;
        });
        sessions.announce(ended);
        profiles.forget(id);
        others.forEach(other -> other.accountEnded(user));
        tell(Kind.ACCOUNT_DELETED, contact);
        log.atInfo().addKeyValue("user_id", id).log("account_deleted");
    }

    private UserEntity confirmed(UUID id, Asking asking) {
        UserEntity user = live(id);
        if (!passwordCheck.matches(user.getPhoneHash(), Optional.of(user), asking.password(), asking.captchaToken(), asking.clientAddress())) {
            throw wrongPassword();
        }
        return user;
    }

    private UserEntity live(UUID id) {
        return users.findByIdAndDeletedAtIsNull(id).filter(UserEntity::isActive).orElseThrow(MyAccount::gone);
    }

    private void tell(Kind kind, Contact contact) {
        messages.notice(Message.notice(kind, contact.phone(), contact.email()));
    }

    /** Not 401: the app would think that its token has expired. */
    private static ApiException wrongPassword() {
        return new ApiException(HttpStatus.FORBIDDEN, "WRONG_PASSWORD", "The password is not correct");
    }

    private static ApiException gone() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "This account does not exist any more");
    }
}
