package com.uber.auth.otp;

import com.uber.auth.AuthProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * Remembers for a few minutes that somebody has entered the right password and now needs a
 * code. The second step shows this token instead of the password, and without it a code
 * alone opens nothing. Redis holds only its SHA-256.
 */
@Component
public class LoginChallenges {

    /** @param generation of the logins at that time: a password changed since then makes the challenge worthless */
    public record Challenge(UUID userId, long generation) {
    }

    private final StringRedisTemplate redis;
    private final Duration life;

    public LoginChallenges(StringRedisTemplate redis, AuthProperties properties) {
        this.redis = redis;
        this.life = properties.otp().codeTtl();
    }

    public String open(UUID userId, long generation) {
        String token = Codes.randomToken();
        redis.opsForValue().set(key(token), userId + " " + generation, life);
        return token;
    }

    public Optional<Challenge> find(String token) {
        return Optional.ofNullable(redis.opsForValue().get(key(token))).map(value -> {
            String[] parts = value.split(" ");
            return new Challenge(UUID.fromString(parts[0]), Long.parseLong(parts[1]));
        });
    }

    public void close(String token) {
        redis.delete(key(token));
    }

    private static String key(String token) {
        return "auth:challenge:" + Codes.sha256(token);
    }
}
