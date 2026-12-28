package com.uber.auth.api;

import com.uber.auth.otp.Codes;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * Request and response bodies of /api/v1/auth. Records are an allowlist: JSON can
 * only fill the fields listed here, so a body with {"role":"ADMIN"} or
 * {"kycStatus":"APPROVED"} changes nothing (mass assignment, OWASP API3).
 * Entities are never bound to request bodies.
 */
public final class AuthDtos {

    /**
     * At least one letter, and nothing invisible: a character that turns the direction of the text around makes one name look
     * like another on the driver's screen. Two joiners are allowed: Hindi, Kannada and others need them inside of words.
     */
    public static final String NAME = "(?=.*\\p{L})(?:[^\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]|[\\x{200C}\\x{200D}])+";
    public static final String NAME_MESSAGE = "must be a name, without control characters or invisible ones";

    private AuthDtos() {
    }

    public record RegisterRequest(
            /* International format with a leading +; spaces and dashes are removed. */
            @NotBlank @Size(max = 32) String phone,
            @NotBlank @Size(max = 120) @Pattern(regexp = NAME, message = NAME_MESSAGE)
            String fullName,
            /* Length only (NIST SP 800-63B): long passphrases are welcome. */
            @NotBlank @Size(min = 8, max = 128) String password,
            @NotBlank @Pattern(regexp = "[A-Za-z][A-Za-z0-9_]{1,31}", message = "must be a city code such as BLR")
            String cityId,
            /* From POST /otp/verify: proves this phone number belongs to the caller. */
            @NotBlank @Size(max = 128) String verificationToken,
            /* Optional, and then with its own token: a code sent to the phone says nothing about a mailbox. */
            @Size(max = 320) String email,
            @Size(max = 128) String emailVerificationToken) {
    }

    /** A phone number, an e-mail address or both: one CAPTCHA is enough, and each gets a code of its own. */
    public record OtpSendRequest(
            @Size(max = 32) String phone,
            @Size(max = 320) String email) {
    }

    /** For each address that was given. */
    public record CodesSent(Codes.Sent phone, Codes.Sent email) {
    }

    /** Either the phone number or the address, and the code that was sent there. */
    public record OtpCheckRequest(
            @Size(max = 32) String phone,
            @Size(max = 320) String email,
            @NotBlank @Pattern(regexp = "[0-9]{6}", message = "must be the 6-digit code") String code) {
    }

    public record OtpCheckResponse(
            String verificationToken,
            long expiresIn) {
    }

    public record LoginRequest(
            @NotBlank @Size(max = 32) String phone,
            @NotBlank @Size(max = 128) String password) {
    }

    /** The second step of an admin's login. */
    public record LoginCodeRequest(
            @NotBlank @Size(max = 128) String challengeToken,
            @NotBlank @Pattern(regexp = "[0-9]{6}", message = "must be the 6-digit code") String code) {
    }

    public record ForgotPasswordRequest(
            @NotBlank @Size(max = 32) String phone) {
    }

    public record ResetPasswordRequest(
            @NotBlank @Size(max = 32) String phone,
            @NotBlank @Pattern(regexp = "[0-9]{6}", message = "must be the 6-digit code") String code,
            @NotBlank @Size(min = 8, max = 128) String newPassword) {
    }

    public record RefreshRequest(
            @NotBlank @Size(max = 128) String refreshToken) {
    }

    /** The answer to a password that was right: tokens (200), or one more question (202). */
    public sealed interface LoginAnswer {
    }

    /** A code is on its way to the admin's phone and mailbox; it belongs to this token. */
    public record CodeNeeded(String challengeToken, long expiresIn, long resendAfter) implements LoginAnswer {
    }

    public record AuthResponse(
            UUID userId,
            String role,
            String tokenType,
            String accessToken,
            long expiresIn,
            String refreshToken) implements LoginAnswer {
    }
}
