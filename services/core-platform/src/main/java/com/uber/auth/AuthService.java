package com.uber.auth;

import com.uber.auth.api.AuthDtos.AuthResponse;
import com.uber.auth.api.AuthDtos.CodeNeeded;
import com.uber.auth.api.AuthDtos.CodesSent;
import com.uber.auth.api.AuthDtos.LoginAnswer;
import com.uber.auth.api.AuthDtos.LoginRequest;
import com.uber.auth.api.AuthDtos.OtpCheckResponse;
import com.uber.auth.api.AuthDtos.RegisterRequest;
import com.uber.auth.crypto.EmailAddresses;
import com.uber.auth.crypto.PasswordHasher;
import com.uber.auth.crypto.PhoneNumbers;
import com.uber.auth.crypto.ThrowawayMail;
import com.uber.auth.message.Message;
import com.uber.auth.message.Message.Kind;
import com.uber.auth.message.MessageQueue;
import com.uber.auth.otp.Codes;
import com.uber.auth.otp.Codes.Proof;
import com.uber.auth.otp.Codes.Purpose;
import com.uber.auth.otp.Codes.Subject;
import com.uber.auth.otp.LoginChallenges;
import com.uber.auth.risk.CaptchaVerifier;
import com.uber.auth.risk.LoginRisk;
import com.uber.auth.risk.PasswordCheck;
import com.uber.auth.token.AccessTokens;
import com.uber.auth.token.RefreshTokens;
import com.uber.auth.token.RefreshTokens.Rotation;
import com.uber.auth.token.Sessions;
import com.uber.auth.user.Accounts;
import com.uber.auth.user.Accounts.Contact;
import com.uber.auth.user.Accounts.NewAccount;
import com.uber.auth.user.Role;
import com.uber.auth.user.UserEntity;
import com.uber.auth.user.UserRepository;
import com.uber.common.web.ApiException;
import com.uber.pricing.PricingProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Everything one can do without being logged in: codes, sign-up, login, a forgotten
 * password, token refresh and logout.
 *
 * <p>Logs carry the user ID only: never phone numbers, addresses, names, passwords, codes or
 * tokens. Argon2id runs outside any database transaction: ~50 ms of CPU must not hold
 * one of the pool's 20 connections.
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository users;
    private final Accounts accounts;
    private final PhoneNumbers phones;
    private final EmailAddresses emails;
    private final ThrowawayMail throwawayMail;
    private final PasswordHasher passwords;
    private final PasswordCheck passwordCheck;
    private final AccessTokens accessTokens;
    private final RefreshTokens refreshTokens;
    private final Sessions sessions;
    private final LoginRisk risk;
    private final CaptchaVerifier captcha;
    private final Codes codes;
    private final LoginChallenges challenges;
    private final MessageQueue messages;
    private final PricingProperties pricing;
    private final AuthProperties.Otp config;

    public AuthService(UserRepository users, Accounts accounts, PhoneNumbers phones, EmailAddresses emails, ThrowawayMail throwawayMail,
                       PasswordHasher passwords, PasswordCheck passwordCheck, AccessTokens accessTokens, RefreshTokens refreshTokens, Sessions sessions, LoginRisk risk,
                       CaptchaVerifier captcha, Codes codes, LoginChallenges challenges, MessageQueue messages, PricingProperties pricing, AuthProperties properties) {
        this.users = users;
        this.accounts = accounts;
        this.phones = phones;
        this.emails = emails;
        this.throwawayMail = throwawayMail;
        this.passwords = passwords;
        this.passwordCheck = passwordCheck;
        this.accessTokens = accessTokens;
        this.refreshTokens = refreshTokens;
        this.sessions = sessions;
        this.risk = risk;
        this.captcha = captcha;
        this.codes = codes;
        this.challenges = challenges;
        this.messages = messages;
        this.pricing = pricing;
        this.config = properties.otp();
    }

    // --- Codes for a phone number and an e-mail address ---------------------------

    /**
     * Sends a code to each address given. The answer is the same whether or not it already
     * belongs to an account, so this cannot be used to find accounts. If one of the two
     * fails, asking again is harmless: the other one is not sent twice within 30 s.
     */
    public CodesSent sendCodes(String phone, String email, String captchaToken, String clientAddress) {
        if (phone == null && email == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "ADDRESS_REQUIRED", "Give a phone number, an e-mail address or both");
        }
        String number = phone == null ? null : mobileNumber(phone);
        String address = email == null ? null : EmailAddresses.normalized(email);
        if (address != null && throwawayMail.isFrom(address)) {   // every address of an account was proven with a code from here
            throw new ApiException(HttpStatus.BAD_REQUEST, "THROWAWAY_EMAIL", "This address only lives for a few minutes. Give one where you can be reached later, or none");
        }
        captcha.require(captchaToken, clientAddress);
        return new CodesSent(
                number == null ? null : codes.send(Purpose.PHONE, ofPhone(number), code -> Message.code(Kind.SIGN_UP, code, number, null)),
                address == null ? null : codes.send(Purpose.EMAIL, ofEmail(address), code -> Message.code(Kind.SIGN_UP, code, null, address)));
    }

    public OtpCheckResponse checkCode(String phone, String email, String code) {
        if ((phone == null) == (email == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "ADDRESS_REQUIRED", "Give either the phone number or the e-mail address the code was sent to");
        }
        Proof proof = phone != null ? codes.prove(Purpose.PHONE, ofPhone(Accounts.normalizedPhone(phone)), code)
                : codes.prove(Purpose.EMAIL, ofEmail(EmailAddresses.normalized(email)), code);
        return new OtpCheckResponse(proof.token(), proof.expiresIn().toSeconds());
    }

    // --- Sign-up --------------------------------------------------------------------

    /** Public sign-up always creates a RIDER. */
    public AuthResponse register(RegisterRequest request) {
        return register(new NewAccount(request.phone(), request.email(), request.fullName(), request.password(), request.cityId()),
                request.verificationToken(), request.emailVerificationToken(), Role.RIDER, user -> { });
    }

    /**
     * Opens an account for a phone number (and an e-mail address, if given) that the caller
     * has proven to own, and logs in.
     *
     * @param role    chosen by the calling code, never read from the request
     * @param profile what else belongs to the account; saved in the same transaction
     */
    public AuthResponse register(NewAccount request, String phoneToken, String emailToken, Role role, Consumer<UserEntity> profile) {
        if (!pricing.cities().containsKey(request.cityId().toUpperCase(Locale.ROOT))) {   // with a typing mistake, a driver would be approved and never get a ride
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNKNOWN_CITY", "We are not in this city yet");
        }
        Subject phone = ofPhone(Accounts.normalizedPhone(request.phone()));
        Subject email = request.email() == null ? null : ofEmail(EmailAddresses.normalized(request.email()));
        // Ownership first: only someone who received the code learns whether the
        // number already has an account (409), so sign-up cannot list accounts.
        if (!codes.isProven(Purpose.PHONE, phone, phoneToken)) {
            throw phoneNotVerified();
        }
        if (email != null && !codes.isProven(Purpose.EMAIL, email, emailToken)) {
            throw emailNotVerified();
        }
        UserEntity user = accounts.create(request, role, () -> {
            // Used up only now, after everything that may answer "try again" (503
            // when many people sign up at once): the retry needs the tokens.
            if (!codes.consumeProof(Purpose.PHONE, phone, phoneToken)) {
                throw phoneNotVerified();   // a second request with the same token was faster
            }
            if (email != null && !codes.consumeProof(Purpose.EMAIL, email, emailToken)) {
                throw emailNotVerified();
            }
        }, profile);
        log.atInfo().addKeyValue("user_id", user.getId()).addKeyValue("role", role).log("user_registered");
        return startSession(user);
    }

    // --- Login ----------------------------------------------------------------------

    /** Riders and drivers get their tokens. An admin's password alone is not enough: a code goes to their phone and mailbox. */
    public LoginAnswer login(LoginRequest request, String captchaToken, String clientAddress) {
        String phoneHash = phones.hash(PhoneNumbers.normalize(request.phone()).orElse(request.phone()));
        Optional<UserEntity> found = users.findByPhoneHashAndDeletedAtIsNull(phoneHash);
        if (!passwordCheck.matches(phoneHash, found, request.password(), captchaToken, clientAddress)) {
            // One answer for unknown phone, wrong password and disabled account.
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Phone number or password is incorrect");
        }
        UserEntity user = found.orElseThrow();
        if (user.getRole() == Role.ADMIN) {
            Contact contact = accounts.contact(user);
            Codes.Sent sent = codes.send(Purpose.ADMIN_LOGIN, ofUser(user.getId()),
                    code -> Message.code(Kind.ADMIN_LOGIN, code, contact.phone(), contact.email()));
            log.atInfo().addKeyValue("user_id", user.getId()).log("admin_login_needs_code");
            return new CodeNeeded(challenges.open(user.getId(), user.getSessionGeneration()), sent.expiresIn(), sent.resendAfter());
        }
        log.atInfo().addKeyValue("user_id", user.getId()).log("user_logged_in");
        return startSession(user);
    }

    /** The second step for admins. The account is read again: it may have been blocked since, or have a new password. */
    public AuthResponse loginWithCode(String challengeToken, String code) {
        LoginChallenges.Challenge challenge = challenges.find(challengeToken).orElseThrow(AuthService::logInAgain);
        codes.use(Purpose.ADMIN_LOGIN, ofUser(challenge.userId()), code);
        challenges.close(challengeToken);
        UserEntity user = users.findByIdAndDeletedAtIsNull(challenge.userId())
                .filter(u -> u.isActive() && u.getSessionGeneration() == challenge.generation()).orElseThrow(AuthService::logInAgain);
        log.atInfo().addKeyValue("user_id", user.getId()).log("user_logged_in");
        return startSession(user);
    }

    // --- Forgotten password -----------------------------------------------------------

    /**
     * The same answer in the same time, account or not: only the worker that sends the
     * message looks. A code goes to the phone and, if there is one, the mailbox.
     */
    public Codes.Sent forgotPassword(String phone, String captchaToken, String clientAddress) {
        String number = mobileNumber(phone);
        captcha.require(captchaToken, clientAddress);
        String phoneHash = phones.hash(number);
        return codes.send(Purpose.PASSWORD_RESET, Subject.of(phoneHash), code -> Message.codeForAccountOf(phoneHash, code));
    }

    /** Sets the password and ends every login. The user then logs in with it. */
    public void resetPassword(String phone, String code, String newPassword) {
        String phoneHash = phones.hash(Accounts.normalizedPhone(phone));
        Subject subject = Subject.of(phoneHash);
        codes.check(Purpose.PASSWORD_RESET, subject, code);
        String hash = passwords.hash(newPassword);   // may say "busy, try again", and then the code must still work
        codes.use(Purpose.PASSWORD_RESET, subject, code);
        UserEntity user = accounts.resettable(phoneHash).orElseThrow(AuthService::noCode);   // somebody guessed a code that was sent to nobody
        sessions.announce(accounts.setPassword(user.getId(), null, hash, Sessions.Why.PASSWORD_RESET).orElseThrow(AuthService::noCode));
        risk.clear(phoneHash);   // they have proven who they are: no CAPTCHA because of the tries before
        Contact contact = accounts.contact(user);
        messages.notice(Message.notice(Kind.PASSWORD_CHANGED, contact.phone(), contact.email()));
        log.atInfo().addKeyValue("user_id", user.getId()).log("password_reset");
    }

    // --- Tokens -----------------------------------------------------------------------

    /**
     * Swaps the refresh token for a new one. A Redis outage surfaces as 503
     * (ApiExceptionHandler), never as 401: an app that got 401 would throw its
     * token away and log the user out over a short blip.
     *
     * <p>Everything that can say "try again" comes before the swap. With Postgres read after it, an
     * outage of half a minute used the token up, the answer with the new one was a 503, and the app's
     * next try looked like a thief's.
     */
    public AuthResponse refresh(String refreshToken) {
        RefreshTokens.Session session = refreshTokens.session(refreshToken).orElseThrow(AuthService::invalidRefreshToken);
        Optional<UserEntity> found = users.findByIdAndDeletedAtIsNull(session.userId())
                .filter(u -> u.isActive() && u.getSessionGeneration() == session.generation());
        if (found.isEmpty()) {   // deleted, blocked, or a login that was ended
            refreshTokens.revoke(refreshToken);
            throw invalidRefreshToken();
        }
        UserEntity user = found.get();
        return switch (refreshTokens.rotate(refreshToken)) {
            case Rotation.Rotated(UUID userId, long generation, String newToken) -> response(user, newToken);
            case Rotation.Concurrent(UUID userId, long generation, String newToken) -> {
                // Another request from the same app swapped this token moments ago.
                log.atInfo().addKeyValue("user_id", userId).log("refresh_token_shared_within_grace");
                yield response(user, newToken);
            }
            case Rotation.Reused(UUID userId) -> {
                log.atWarn().addKeyValue("user_id", userId).log("refresh_token_reused");
                throw new ApiException(HttpStatus.UNAUTHORIZED, "REFRESH_TOKEN_REUSED",
                        "This refresh token was already used; the session has been ended. Log in again.");
            }
            case Rotation.Unknown() -> throw invalidRefreshToken();
        };
    }

    public void logout(String refreshToken) {
        refreshTokens.revoke(refreshToken);
    }

    /** For an account that has just logged in or changed its password. */
    public AuthResponse startSession(UserEntity user) {
        return response(user, refreshTokens.start(user.getId(), user.getSessionGeneration()));
    }

    private AuthResponse response(UserEntity user, String refreshToken) {
        AccessTokens.Issued access = accessTokens.issue(user);
        return new AuthResponse(user.getId(), user.getRole().name(), "Bearer", access.token(),
                access.expiresIn().toSeconds(), refreshToken);
    }

    // --- helpers ------------------------------------------------------------------------

    /** Fraud with SMS goes to expensive foreign and special numbers: only numbers that can belong to a rider here get codes. */
    private String mobileNumber(String input) {
        String number = Accounts.normalizedPhone(input);
        if (config.allowedNumbers().stream().noneMatch(allowed -> allowed.matcher(number).matches())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_NUMBER", "Codes can only be sent to mobile numbers in India");
        }
        return number;
    }

    private Subject ofPhone(String number) {
        return Subject.of(phones.hash(number));
    }

    private Subject ofEmail(String address) {
        return new Subject(emails.mailboxHash(address), emails.hash(address));
    }

    private Subject ofUser(UUID id) {
        return Subject.of(phones.hash("user:" + id));
    }

    /** For a new address of an existing account. */
    public void consumeEmailProof(String address, String token) {
        if (!codes.consumeProof(Purpose.EMAIL, ofEmail(address), token)) {
            throw emailNotVerified();
        }
    }

    private static ApiException phoneNotVerified() {
        return new ApiException(HttpStatus.BAD_REQUEST, "PHONE_NOT_VERIFIED",
                "Verify the phone number first (POST /api/v1/auth/otp/request, then /otp/verify)");
    }

    private static ApiException emailNotVerified() {
        return new ApiException(HttpStatus.BAD_REQUEST, "EMAIL_NOT_VERIFIED",
                "Verify the e-mail address first (POST /api/v1/auth/otp/request, then /otp/verify)");
    }

    private static ApiException noCode() {
        return new ApiException(HttpStatus.BAD_REQUEST, "CODE_EXPIRED", "There is no active code; request a new one");
    }

    private static ApiException logInAgain() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "LOGIN_EXPIRED", "This took too long; enter your password again");
    }

    private static ApiException invalidRefreshToken() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN", "The refresh token is not valid; log in again");
    }
}
