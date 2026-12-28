package com.uber.auth.api;

import com.uber.auth.AuthService;
import com.uber.auth.api.AuthDtos.AuthResponse;
import com.uber.auth.api.AuthDtos.CodeNeeded;
import com.uber.auth.api.AuthDtos.CodesSent;
import com.uber.auth.api.AuthDtos.ForgotPasswordRequest;
import com.uber.auth.api.AuthDtos.LoginAnswer;
import com.uber.auth.api.AuthDtos.LoginCodeRequest;
import com.uber.auth.api.AuthDtos.LoginRequest;
import com.uber.auth.api.AuthDtos.OtpCheckRequest;
import com.uber.auth.api.AuthDtos.OtpCheckResponse;
import com.uber.auth.api.AuthDtos.OtpSendRequest;
import com.uber.auth.api.AuthDtos.RefreshRequest;
import com.uber.auth.api.AuthDtos.RegisterRequest;
import com.uber.auth.api.AuthDtos.ResetPasswordRequest;
import com.uber.auth.otp.Codes;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Public endpoints: the only ones reachable without an access token (see
 * SecurityConfig). Errors are application/problem+json with a stable "code".
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    /**
     * Step 1 of sign-up: a code to the phone number, the e-mail address or both. Needs a
     * CAPTCHA token in X-Captcha-Token. 202 whether or not there is an account.
     */
    @PostMapping("/otp/request")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public CodesSent requestCode(@Valid @RequestBody OtpSendRequest request,
                                 @RequestHeader(name = "X-Captcha-Token", required = false) String captchaToken,
                                 HttpServletRequest http) {
        return auth.sendCodes(request.phone(), request.email(), captchaToken, http.getRemoteAddr());
    }

    /** Step 2, once per address: the typed code, exchanged for a verification token (single use, 10 minutes). */
    @PostMapping("/otp/verify")
    public OtpCheckResponse verifyCode(@Valid @RequestBody OtpCheckRequest request) {
        return auth.checkCode(request.phone(), request.email(), request.code());
    }

    /** Step 3: the account, with the verification token from step 2. */
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public AuthResponse register(@Valid @RequestBody RegisterRequest request) {
        return auth.register(request);
    }

    /**
     * The client address is the real caller's: Envoy writes it into x-envoy-external-address,
     * whatever the caller has sent, and Tomcat makes getRemoteAddr() return it (server.tomcat.remoteip).
     * Without that, every request would seem to come from Envoy, and 10 failed
     * logins anywhere would put a CAPTCHA in front of everyone.
     *
     * <p>200 with tokens, or 202 for an admin: POST /login/code comes next.
     */
    @PostMapping("/login")
    public ResponseEntity<LoginAnswer> login(@Valid @RequestBody LoginRequest request,
                                             @RequestHeader(name = "X-Captcha-Token", required = false) String captchaToken,
                                             HttpServletRequest http) {
        LoginAnswer answer = auth.login(request, captchaToken, http.getRemoteAddr());
        return ResponseEntity.status(answer instanceof CodeNeeded ? HttpStatus.ACCEPTED : HttpStatus.OK).body(answer);
    }

    /** The second step for admins. */
    @PostMapping("/login/code")
    public AuthResponse loginWithCode(@Valid @RequestBody LoginCodeRequest request) {
        return auth.loginWithCode(request.challengeToken(), request.code());
    }

    /** Needs a CAPTCHA token. 202 whether or not there is an account. */
    @PostMapping("/password/forgot")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Codes.Sent forgotPassword(@Valid @RequestBody ForgotPasswordRequest request,
                                     @RequestHeader(name = "X-Captcha-Token", required = false) String captchaToken,
                                     HttpServletRequest http) {
        return auth.forgotPassword(request.phone(), captchaToken, http.getRemoteAddr());
    }

    @PostMapping("/password/reset")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void resetPassword(@Valid @RequestBody ResetPasswordRequest request) {
        auth.resetPassword(request.phone(), request.code(), request.newPassword());
    }

    @PostMapping("/refresh")
    public AuthResponse refresh(@Valid @RequestBody RefreshRequest request) {
        return auth.refresh(request.refreshToken());
    }

    /** Always 204, whether or not the session still existed. */
    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@Valid @RequestBody RefreshRequest request) {
        auth.logout(request.refreshToken());
    }
}
