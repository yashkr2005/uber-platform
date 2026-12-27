package com.uber.auth.risk;

import com.uber.auth.AuthProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * Counts failed logins in Redis and says when a login must first pass a CAPTCHA
 * ("step-up"): after 3 failures for one phone (keyed hash) within 15 minutes, 10
 * from one client address within 10 minutes, or 120 of everybody together within
 * one minute (defaults). Honest users never see a challenge; guessing passwords
 * gets expensive.
 *
 * <p>The last one is for botnets, which have another address and another phone for
 * each try, so the first two never see them. Each try costs us an Argon2id hash, 50 ms
 * of a CPU: 40 a second kept a small server so busy that riders waited for their
 * bookings. While it lasts everybody solves a CAPTCHA to log in, and a bot is turned
 * away for next to nothing. People who are logged in notice nothing.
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

    private static final String EVERYBODY = "risk:login:all";

    /** Who failed too often: the first that is true, in this order. */
    public enum Reason { PHONE, ADDRESS, EVERYBODY }

    private final StringRedisTemplate redis;
    private final AuthProperties.Captcha config;

    public LoginRisk(StringRedisTemplate redis, AuthProperties properties) {
        this.redis = redis;
        this.config = properties.captcha();
    }

    /** @return why this login needs a CAPTCHA first; empty: it needs none */
    public Optional<Reason> challenge(String phoneHash, String clientAddress) {
        List<String> counts = redis.opsForValue().multiGet(List.of(phoneKey(phoneHash), addressKey(clientAddress), EVERYBODY));
        if (count(counts, 0) >= config.phoneFailThreshold()) {
            return Optional.of(Reason.PHONE);
        }
        if (count(counts, 1) >= config.ipFailThreshold()) {
            return Optional.of(Reason.ADDRESS);
        }
        return count(counts, 2) >= config.allFailThreshold() ? Optional.of(Reason.EVERYBODY) : Optional.empty();
    }

    public void recordFailure(String phoneHash, String clientAddress) {
        redis.execute(COUNT, List.of(phoneKey(phoneHash)), String.valueOf(config.phoneWindow().toMillis()));
        redis.execute(COUNT, List.of(addressKey(clientAddress)), String.valueOf(config.ipWindow().toMillis()));
        recordFlood();
    }

    /**
     * A try nobody had the time to look at: no fault of this phone or address, but in a flood most
     * tries end like that. Without them the count would need a quarter of the minute to see one.
     */
    public void recordFlood() {
        redis.execute(COUNT, List.of(EVERYBODY), String.valueOf(config.allWindow().toMillis()));
    }

    /** A successful login clears the phone's counter (the other two keep running). */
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
