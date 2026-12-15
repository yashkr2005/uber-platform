package com.uber.auth.api;

import com.uber.auth.AuthService;
import com.uber.auth.api.AuthDtos.AuthResponse;
import com.uber.auth.api.AuthDtos.LoginRequest;
import com.uber.auth.api.AuthDtos.RefreshRequest;
import com.uber.auth.api.AuthDtos.RegisterRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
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

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public AuthResponse register(@Valid @RequestBody RegisterRequest request) {
        return auth.register(request);
    }

    /**
     * The client address is the real caller's: Envoy appends it to X-Forwarded-For
     * and server.forward-headers-strategy=native makes getRemoteAddr() return it.
     * Without that, every request would seem to come from Envoy, and 10 failed
     * logins anywhere would put a CAPTCHA in front of everyone.
     */
    @PostMapping("/login")
    public AuthResponse login(@Valid @RequestBody LoginRequest request,
                              @RequestHeader(name = "X-Captcha-Token", required = false) String captchaToken,
                              HttpServletRequest http) {
        return auth.login(request, captchaToken, http.getRemoteAddr());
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
