package com.uber.auth.otp;

import com.uber.auth.AuthProperties;
import com.uber.auth.crypto.PhoneNumbers;
import com.uber.auth.risk.CaptchaVerifier;
import com.uber.common.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/**
 * Proves that whoever signs up owns the phone number: a 6-digit code goes out
 * by SMS, and only someone who types it back gets a single-use verification
 * token, which sign-up requires.
 *
 * <ol>
 *   <li>{@link #sendCode}: CAPTCHA first (every SMS costs money, and bots that
 *       trigger thousands of them to expensive numbers, "SMS pumping", are the
 *       main abuse). Then limits: country codes, 3 codes per number per 10 min,
 *       10 per day, and a global budget per minute that caps the bill.</li>
 *   <li>{@link #checkCode}: 5 wrong tries delete the code. A right code
 *       deletes it too (single use) and stores a verification token.</li>
 *   <li>{@link #consumeVerification}: sign-up uses the token up.</li>
 * </ol>
 *
 * <p>Redis never holds a usable code or token: the code as an HMAC with the
 * server's phone pepper (a leaked dump cannot be brute-forced offline, even
 * though there are only a million codes), the token as a SHA-256. A number's
 * keys share a hash tag ({@code otp:{<phone hash>}:...}), so each script
 * touches one Redis Cluster slot.
 */
@Service
public class PhoneVerification {

    private static final Logger log = LoggerFactory.getLogger(PhoneVerification.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** INCR with an expiry set in the same step (a crash in between must not leave a counter forever). */
    private static final RedisScript<Long> COUNT = RedisScript.of("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then
              redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);

    /** A new code replaces any earlier one for the number, with a fresh attempt counter. */
    private static final RedisScript<Long> STORE = RedisScript.of("""
            redis.call('DEL', KEYS[1])
            redis.call('HSET', KEYS[1], 'mac', ARGV[1], 'attempts', 0)
            redis.call('PEXPIRE', KEYS[1], ARGV[2])
            return 1
            """, Long.class);

    /**
     * KEYS: 1 the code, 2 the verification. ARGV: 1 HMAC of the typed code,
     * 2 max attempts, 3 SHA-256 of the new verification token, 4 its TTL ms.
     * Comparing HMACs is not constant-time, which is fine: timing could only
     * reveal bytes of an HMAC under a key the caller does not have.
     */
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> CHECK = RedisScript.of("""
            local otp = redis.call('HMGET', KEYS[1], 'mac', 'attempts')
            if not otp[1] then
              return {'NONE'}
            end
            if otp[1] == ARGV[1] then
              redis.call('DEL', KEYS[1])
              redis.call('SET', KEYS[2], ARGV[3], 'PX', ARGV[4])
              return {'OK'}
            end
            local attempts = redis.call('HINCRBY', KEYS[1], 'attempts', 1)
            if attempts >= tonumber(ARGV[2]) then
              redis.call('DEL', KEYS[1])
              return {'LOCKED'}
            end
            return {'WRONG'}
            """, List.class);

    /** Deletes the verification only when the token matches: a wrong guess cannot burn the real one. */
    private static final RedisScript<Long> CONSUME = RedisScript.of("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              redis.call('DEL', KEYS[1])
              return 1
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final PhoneNumbers phones;
    private final CaptchaVerifier captcha;
    private final SmsSender sms;
    private final AuthProperties.Otp config;

    public PhoneVerification(StringRedisTemplate redis, PhoneNumbers phones, CaptchaVerifier captcha, SmsSender sms,
                             AuthProperties properties) {
        this.redis = redis;
        this.phones = phones;
        this.captcha = captcha;
        this.sms = sms;
        this.config = properties.otp();
    }

    public record Verification(String token, Duration expiresIn) {
    }

    /**
     * Sends a code to the number. The answer is the same whether or not the
     * number already has an account, so this cannot be used to find accounts.
     */
    public void sendCode(String e164Phone, String captchaToken, String clientAddress) {
        if (config.allowedCountryCodes().stream().noneMatch(e164Phone::startsWith)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_COUNTRY", "Sign-up is not available for this country");
        }
        if (!captcha.verify(captchaToken, clientAddress)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "CAPTCHA_REQUIRED", "Complete the CAPTCHA and send its token in X-Captcha-Token");
        }
        String phoneHash = phones.hash(e164Phone);
        if (count(key(phoneHash, "sends"), config.sendWindow()) > config.sendsPerPhone()
                || count(key(phoneHash, "sends-day"), Duration.ofDays(1)) > config.sendsPerPhonePerDay()) {
            log.atInfo().log("otp_phone_limit_reached");
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "OTP_RATE_LIMITED",
                    "Too many codes for this number; try again later");
        }
        long minute = Instant.now().getEpochSecond() / 60;
        if (count("otp:budget:" + minute, Duration.ofMinutes(2)) > config.sendsPerMinute()) {
            log.atWarn().log("otp_global_budget_exhausted");   // a spike worth an alert: possible SMS pumping
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "OTP_UNAVAILABLE", "Codes are temporarily unavailable; try again shortly");
        }

        String code = "%06d".formatted(RANDOM.nextInt(1_000_000));
        redis.execute(STORE, List.of(key(phoneHash, "code")), codeMac(phoneHash, code), String.valueOf(config.codeTtl().toMillis()));
        sms.send(e164Phone, code + " is your verification code. It expires in "
                + config.codeTtl().toMinutes() + " minutes. Never share it.");
        log.atInfo().log("otp_sent");
    }

    /** Checks a typed code; on success returns a single-use token that sign-up requires. */
    public Verification checkCode(String e164Phone, String code) {
        String phoneHash = phones.hash(e164Phone);
        String token = randomToken();
        List<?> result = redis.execute(CHECK, List.of(key(phoneHash, "code"), key(phoneHash, "verified")),
                codeMac(phoneHash, code), String.valueOf(config.maxAttempts()), sha256(token),
                String.valueOf(config.verificationTtl().toMillis()));
        String outcome = result == null || result.isEmpty() ? "NONE" : String.valueOf(result.get(0));
        return switch (outcome) {
            case "OK" -> {
                log.atInfo().log("otp_verified");
                yield new Verification(token, config.verificationTtl());
            }
            case "WRONG" -> throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CODE", "The code is not correct");
            case "LOCKED" -> {
                log.atInfo().log("otp_locked");
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_ATTEMPTS",
                        "Too many wrong codes; request a new one");
            }
            default -> throw new ApiException(HttpStatus.BAD_REQUEST, "CODE_EXPIRED", "No active code for this number; request a new one");
        };
    }

    /** True while {@link #consumeVerification} would work. Uses nothing up. */
    public boolean isVerified(String phoneHash, String token) {
        return token != null && token.length() <= 128 && sha256(token).equals(redis.opsForValue().get(key(phoneHash, "verified")));
    }

    /** True once: when the token is the one issued for this number's phone hash and has not expired. */
    public boolean consumeVerification(String phoneHash, String token) {
        if (token == null || token.length() > 128) {
            return false;
        }
        Long consumed = redis.execute(CONSUME, List.of(key(phoneHash, "verified")), sha256(token));
        return consumed != null && consumed == 1;
    }

    private long count(String key, Duration window) {
        Long count = redis.execute(COUNT, List.of(key), String.valueOf(window.toMillis()));
        return count == null ? 0 : count;
    }

    private static String key(String phoneHash, String part) {
        return "otp:{" + phoneHash + "}:" + part;
    }

    /** HMAC-SHA256 with the phone pepper, bound to the number: the same code for two numbers differs. */
    private String codeMac(String phoneHash, String code) {
        return phones.hash("otp:" + phoneHash + ":" + code);
    }

    private static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
