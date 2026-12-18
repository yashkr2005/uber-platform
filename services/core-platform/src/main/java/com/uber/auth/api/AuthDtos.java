package com.uber.auth.api;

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

    private AuthDtos() {
    }

    public record RegisterRequest(
            /* International format with a leading +; spaces and dashes are removed. */
            @NotBlank @Size(max = 32) String phone,
            @NotBlank @Size(max = 120) @Pattern(regexp = "[^\\p{Cntrl}]+", message = "must not contain control characters")
            String fullName,
            /* Length only (NIST SP 800-63B): long passphrases are welcome. */
            @NotBlank @Size(min = 8, max = 128) String password,
            @NotBlank @Pattern(regexp = "[A-Za-z][A-Za-z0-9_]{1,31}", message = "must be a city code such as BLR")
            String cityId,
            /* From POST /otp/verify: proves this phone number belongs to the caller. */
            @NotBlank @Size(max = 128) String verificationToken) {
    }

    public record OtpSendRequest(
            @NotBlank @Size(max = 32) String phone) {
    }

    public record OtpCheckRequest(
            @NotBlank @Size(max = 32) String phone,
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

    public record RefreshRequest(
            @NotBlank @Size(max = 128) String refreshToken) {
    }

    public record AuthResponse(
            UUID userId,
            String role,
            String tokenType,
            String accessToken,
            long expiresIn,
            String refreshToken) {
    }
}
