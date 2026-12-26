package com.uber.auth.account;

import com.uber.auth.account.MyAccount.Asking;
import com.uber.auth.account.MyAccount.Me;
import com.uber.auth.api.AuthDtos.AuthResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * "My account", for riders, drivers and admins. No call takes a user ID: it is always the one in
 * the token. After several wrong passwords, X-Captcha-Token is needed, as for the login.
 */
@RestController
@RequestMapping("/api/v1/me")
public class MeController {

    private static final String CAPTCHA = "X-Captcha-Token";

    private final MyAccount account;

    public MeController(MyAccount account) {
        this.account = account;
    }

    public record PasswordRequest(@NotBlank @Size(max = 128) String currentPassword, @NotBlank @Size(min = 8, max = 128) String newPassword) {
    }

    /** @param verificationToken from POST /api/v1/auth/otp/verify, for the new address */
    public record EmailRequest(@NotBlank @Size(max = 128) String password, @NotBlank @Size(max = 320) String email,
                               @NotBlank @Size(max = 128) String verificationToken) {
    }

    public record DeletionRequest(@NotBlank @Size(max = 128) String password) {
    }

    @GetMapping
    public Me show(@AuthenticationPrincipal Jwt token) {
        return account.show(id(token));
    }

    /** All other phones are logged out; this one goes on with the tokens in the answer. */
    @PostMapping("/password")
    public AuthResponse changePassword(@AuthenticationPrincipal Jwt token, @Valid @RequestBody PasswordRequest request, HttpServletRequest http) {
        return account.changePassword(id(token), asking(request.currentPassword(), http), request.newPassword());
    }

    @PostMapping("/email")
    public Me changeEmail(@AuthenticationPrincipal Jwt token, @Valid @RequestBody EmailRequest request, HttpServletRequest http) {
        return account.changeEmail(id(token), asking(request.password(), http), request.email(), request.verificationToken());
    }

    @DeleteMapping("/sessions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logOutEverywhere(@AuthenticationPrincipal Jwt token) {
        account.endSessions(id(token));
    }

    /** A POST, not a DELETE: it needs a body, and proxies may drop that of a DELETE. */
    @PostMapping("/deletion")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal Jwt token, @Valid @RequestBody DeletionRequest request, HttpServletRequest http) {
        account.delete(id(token), asking(request.password(), http));
    }

    private static Asking asking(String password, HttpServletRequest http) {
        return new Asking(password, http.getHeader(CAPTCHA), http.getRemoteAddr());
    }

    private static UUID id(Jwt token) {
        return UUID.fromString(token.getSubject());
    }
}
