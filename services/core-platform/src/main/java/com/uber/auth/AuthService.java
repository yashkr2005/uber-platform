package com.uber.auth;

import com.uber.auth.api.AuthDtos.AuthResponse;
import com.uber.auth.api.AuthDtos.LoginRequest;
import com.uber.auth.api.AuthDtos.OtpCheckResponse;
import com.uber.auth.api.AuthDtos.RegisterRequest;
import com.uber.auth.crypto.PasswordHasher;
import com.uber.auth.crypto.PhoneNumbers;
import com.uber.auth.otp.PhoneVerification;
import com.uber.auth.risk.CaptchaVerifier;
import com.uber.auth.risk.LoginRisk;
import com.uber.auth.token.AccessTokens;
import com.uber.auth.token.RefreshTokens;
import com.uber.auth.token.RefreshTokens.Rotation;
import com.uber.auth.user.Accounts;
import com.uber.auth.user.Accounts.NewAccount;
import com.uber.auth.user.Role;
import com.uber.auth.user.UserEntity;
import com.uber.auth.user.UserRepository;
import com.uber.common.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Sign-up, login, token refresh and logout.
 *
 * <p>Logs carry the user ID only: never phone numbers, names, passwords or tokens.
 * Argon2id runs outside any database transaction: ~50 ms of CPU must not hold
 * one of the pool's 20 connections.
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserRepository users;
    private final Accounts accounts;
    private final PhoneNumbers phones;
    private final PasswordHasher passwords;
    private final AccessTokens accessTokens;
    private final RefreshTokens refreshTokens;
    private final LoginRisk risk;
    private final CaptchaVerifier captcha;
    private final PhoneVerification phoneVerification;

    public AuthService(UserRepository users, Accounts accounts, PhoneNumbers phones, PasswordHasher passwords,
                       AccessTokens accessTokens, RefreshTokens refreshTokens,
                       LoginRisk risk, CaptchaVerifier captcha, PhoneVerification phoneVerification) {
        this.users = users;
        this.accounts = accounts;
        this.phones = phones;
        this.passwords = passwords;
        this.accessTokens = accessTokens;
        this.refreshTokens = refreshTokens;
        this.risk = risk;
        this.captcha = captcha;
        this.phoneVerification = phoneVerification;
    }

    public void sendPhoneCode(String phone, String captchaToken, String clientAddress) {
        phoneVerification.sendCode(normalizedPhone(phone), captchaToken, clientAddress);
    }

    public OtpCheckResponse checkPhoneCode(String phone, String code) {
        PhoneVerification.Verification verification = phoneVerification.checkCode(normalizedPhone(phone), code);
        return new OtpCheckResponse(verification.token(), verification.expiresIn().toSeconds());
    }

    /** Public sign-up always creates a RIDER. */
    public AuthResponse register(RegisterRequest request) {
        return register(new NewAccount(request.phone(), request.fullName(), request.password(), request.cityId()),
                request.verificationToken(), Role.RIDER, user -> { });
    }

    /**
     * Opens an account for a phone number the caller has proven to own, and logs in.
     *
     * @param role    chosen by the calling code, never read from the request
     * @param profile what else belongs to the account; saved in the same transaction
     */
    public AuthResponse register(NewAccount request, String verificationToken, Role role, Consumer<UserEntity> profile) {
        String phoneHash = phones.hash(normalizedPhone(request.phone()));
        // Ownership first: only someone who received the code learns whether the
        // number already has an account (409), so sign-up cannot list accounts.
        if (!phoneVerification.isVerified(phoneHash, verificationToken)) {
            throw phoneNotVerified();
        }
        UserEntity user = accounts.create(request, role, () -> {
            // Used up only now, after everything that may answer "try again" (503
            // when many people sign up at once): the retry needs the token.
            if (!phoneVerification.consumeVerification(phoneHash, verificationToken)) {
                throw phoneNotVerified();   // a second request with the same token was faster
            }
        }, profile);
        log.atInfo().addKeyValue("user_id", user.getId()).addKeyValue("role", role).log("user_registered");
        return startSession(user);
    }

    public AuthResponse login(LoginRequest request, String captchaToken, String clientAddress) {
        String phone = PhoneNumbers.normalize(request.phone()).orElse(request.phone());
        String phoneHash = phones.hash(phone);

        // Step-up check first: a CAPTCHA costs the attacker more than Argon2id costs us.
        if (risk.challengeRequired(phoneHash, clientAddress) && !captcha.verify(captchaToken, clientAddress)) {
            log.atInfo().log("login_challenge_required");
            throw new ApiException(HttpStatus.FORBIDDEN, "CAPTCHA_REQUIRED", "Complete the CAPTCHA and send its token in X-Captcha-Token");
        }

        Optional<UserEntity> user = users.findByPhoneHashAndDeletedAtIsNull(phoneHash);
        // Always one full Argon2id check, account or not: the reply time must not reveal which.
        boolean passwordMatches = passwords.matches(request.password(), user.map(UserEntity::getPasswordHash).orElse(null));
        if (user.isEmpty() || !passwordMatches || !user.get().isActive()) {
            risk.recordFailure(phoneHash, clientAddress);
            log.atInfo().log("login_failed");
            // One answer for unknown phone, wrong password and disabled account.
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Phone number or password is incorrect");
        }

        risk.clear(phoneHash);
        log.atInfo().addKeyValue("user_id", user.get().getId()).log("user_logged_in");
        return startSession(user.get());
    }

    /**
     * Swaps the refresh token for a new one. A Redis outage surfaces as 503
     * (ApiExceptionHandler), never as 401: an app that got 401 would throw its
     * token away and log the user out over a short blip.
     */
    public AuthResponse refresh(String refreshToken) {
        return switch (refreshTokens.rotate(refreshToken)) {
            case Rotation.Rotated(UUID userId, String newToken) -> refreshed(userId, newToken);
            case Rotation.Concurrent(UUID userId, String newToken) -> {
                // Another request from the same app swapped this token moments ago.
                log.atInfo().addKeyValue("user_id", userId).log("refresh_token_shared_within_grace");
                yield refreshed(userId, newToken);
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

    /** A new access token for a still-active user; a deleted or disabled account ends the session. */
    private AuthResponse refreshed(UUID userId, String refreshToken) {
        Optional<UserEntity> user = users.findByIdAndDeletedAtIsNull(userId).filter(UserEntity::isActive);
        if (user.isEmpty()) {
            refreshTokens.revoke(refreshToken);
            throw invalidRefreshToken();
        }
        return response(user.get(), refreshToken);
    }

    private AuthResponse startSession(UserEntity user) {
        return response(user, refreshTokens.start(user.getId()));
    }

    private AuthResponse response(UserEntity user, String refreshToken) {
        AccessTokens.Issued access = accessTokens.issue(user);
        return new AuthResponse(user.getId(), user.getRole().name(), "Bearer", access.token(),
                access.expiresIn().toSeconds(), refreshToken);
    }

    private static String normalizedPhone(String input) {
        return Accounts.normalizedPhone(input);
    }

    private static ApiException phoneNotVerified() {
        return new ApiException(HttpStatus.BAD_REQUEST, "PHONE_NOT_VERIFIED",
                "Verify the phone number first (POST /api/v1/auth/otp/request, then /otp/verify)");
    }

    private static ApiException invalidRefreshToken() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN", "The refresh token is not valid; log in again");
    }
}
