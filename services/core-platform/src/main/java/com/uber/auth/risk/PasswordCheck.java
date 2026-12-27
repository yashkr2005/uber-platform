package com.uber.auth.risk;

import com.uber.auth.crypto.PasswordHasher;
import com.uber.auth.user.UserEntity;
import com.uber.common.web.ApiException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Compares a password with an account, for the login and for everything that asks for the
 * password again. All of them share one count of wrong tries: a stolen phone that is
 * logged in would otherwise be a way to try out passwords without any limit.
 */
@Component
public class PasswordCheck {

    private static final Logger log = LoggerFactory.getLogger(PasswordCheck.class);

    private final LoginRisk risk;
    private final CaptchaVerifier captcha;
    private final PasswordHasher passwords;
    private final Map<LoginRisk.Reason, Counter> challenges = new EnumMap<>(LoginRisk.Reason.class);
    private final Counter wrong;

    public PasswordCheck(LoginRisk risk, CaptchaVerifier captcha, PasswordHasher passwords, MeterRegistry meters) {
        this.risk = risk;
        this.captcha = captcha;
        this.passwords = passwords;
        for (LoginRisk.Reason reason : LoginRisk.Reason.values()) {
            challenges.put(reason, meters.counter("auth.login.challenges", "why", reason.name().toLowerCase(Locale.ROOT)));
        }
        this.wrong = meters.counter("auth.login.wrong");
    }

    /**
     * @param user empty: no such account. It takes as long as if there were one, and counts as a wrong try.
     * @throws ApiException after several wrong tries: 403 CAPTCHA_REQUIRED, or 503 CAPTCHA_UNAVAILABLE
     */
    public boolean matches(String phoneHash, Optional<UserEntity> user, String password, String captchaToken, String clientAddress) {
        // The CAPTCHA first: it costs an attacker more than Argon2id costs us.
        risk.challenge(phoneHash, clientAddress).ifPresent(why -> {
            challenges.get(why).increment();
            log.atInfo().addKeyValue("why", why).log("login_challenge_required");
            captcha.require(captchaToken, clientAddress);
        });
        // Always one full Argon2id check, account or not: the reply time must not reveal which.
        boolean right;
        try {
            right = passwords.matches(password, user.map(UserEntity::getPasswordHash).orElse(null));
        } catch (ApiException busy) {   // AUTH_BUSY: more tries than we can look at are a flood too
            risk.recordFlood();
            throw busy;
        }
        if (right && user.isPresent() && user.get().isActive()) {
            risk.clear(phoneHash);
            return true;
        }
        wrong.increment();
        risk.recordFailure(phoneHash, clientAddress);
        log.atInfo().log("login_failed");
        return false;
    }
}
