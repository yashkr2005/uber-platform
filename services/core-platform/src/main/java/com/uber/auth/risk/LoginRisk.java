package com.uber.auth.risk;

import com.uber.auth.AuthProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Counts failed logins in Redis, per phone (keyed hash) and per client address,
 * and says when a login must first pass a CAPTCHA ("step-up"): after 3 failures
 * for one phone within 15 minutes, or 10 failures from one address within 10
 * minutes (defaults). Honest users never see a challenge; guessing passwords
 * gets expensive.
 *
 * <p>A challenge, not a lockout: locking an account after N failures would let
 * anyone lock any rider out by typing wrong passwords for them.
 */
@Component
public class LoginRisk {

    /** INCR and set the expiry in one step: a crash in between must not leave a counter that never expires. */
    private static final RedisScript<Long> COUNT = RedisScript.of("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then
              redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);

    private final StringRedisTemplate redis;
    private final AuthProperties.Captcha config;

    public LoginRisk(StringRedisTemplate redis, AuthProperties properties) {
        this.redis = redis;
        this.config = properties.captcha();
    }

    public boolean challengeRequired(String phoneHash, String clientAddress) {
        List<String> counts = redis.opsForValue().multiGet(List.of(phoneKey(phoneHash), addressKey(clientAddress)));
        return count(counts, 0) >= config.phoneFailThreshold() || count(counts, 1) >= config.ipFailThreshold();
    }

    public void recordFailure(String phoneHash, String clientAddress) {
        redis.execute(COUNT, List.of(phoneKey(phoneHash)), String.valueOf(config.phoneWindow().toMillis()));
        redis.execute(COUNT, List.of(addressKey(clientAddress)), String.valueOf(config.ipWindow().toMillis()));
    }

    /** A successful login clears the phone's counter (the address counter keeps running). */
    public void clear(String phoneHash) {
        redis.delete(phoneKey(phoneHash));
    }

    private static int count(List<String> counts, int index) {
        String value = counts == null ? null : counts.get(index);
        return value == null ? 0 : Integer.parseInt(value);
    }

    private static String phoneKey(String phoneHash) {
        return "risk:login:phone:" + phoneHash;
    }

    private static String addressKey(String clientAddress) {
        return "risk:login:ip:" + clientAddress;
    }
}
