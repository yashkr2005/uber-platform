package com.uber.auth.token;

import com.uber.auth.AuthProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Long-lived refresh tokens, rotated on every use, with reuse detection.
 *
 * <p>A login starts a <em>session</em> ("token family"). Each refresh swaps the
 * token for a new one in the same session. Redis keeps one hash per session,
 * {@code auth:session:<id>} = {user, current}, where current is the SHA-256 of
 * the one valid token: Redis never holds a usable token.
 *
 * <p>If a token that was already swapped shows up again, someone else has a
 * copy: the real app and a thief cannot both hold the current token. Then the
 * whole session is deleted, so the thief's newer token dies too and the user
 * must log in again. (Only rejecting the replay would leave whichever of the
 * two refreshed first with a valid session.)
 *
 * <p>Token format: {@code <session id>.<32 random bytes, base64url>}. The session
 * id lets the check touch a single Redis key, which keeps it atomic (one Lua
 * script) and Redis-Cluster friendly.
 */
@Component
public class RefreshTokens {

    private static final Pattern FORMAT = Pattern.compile(
            "([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\\.[A-Za-z0-9_-]{43}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final RedisScript<Long> START = RedisScript.of("""
            redis.call('HSET', KEYS[1], 'user', ARGV[1], 'current', ARGV[2])
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return 1
            """, Long.class);

    /** Swap the current token for a new one, or revoke the session on reuse. */
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> ROTATE = RedisScript.of("""
            local session = redis.call('HMGET', KEYS[1], 'user', 'current')
            if not session[1] then
              return {'UNKNOWN'}
            end
            if session[2] ~= ARGV[1] then
              redis.call('DEL', KEYS[1])
              return {'REUSED', session[1]}
            end
            redis.call('HSET', KEYS[1], 'current', ARGV[2])
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return {'ROTATED', session[1]}
            """, List.class);

    private final StringRedisTemplate redis;
    private final Duration ttl;

    public RefreshTokens(StringRedisTemplate redis, AuthProperties properties) {
        this.redis = redis;
        this.ttl = properties.refreshTokenTtl();
    }

    public sealed interface Rotation {
        record Rotated(UUID userId, String newToken) implements Rotation {
        }

        record Reused(UUID userId) implements Rotation {
        }

        record Unknown() implements Rotation {
        }
    }

    /** Starts a new session for a login and returns its first token. */
    public String start(UUID userId) {
        String sessionId = UUID.randomUUID().toString();
        String token = newToken(sessionId);
        redis.execute(START, List.of(key(sessionId)), userId.toString(), sha256(token), String.valueOf(ttl.toMillis()));
        return token;
    }

    public Rotation rotate(String presented) {
        Matcher matcher = FORMAT.matcher(presented);
        if (!matcher.matches()) {
            return new Rotation.Unknown();
        }
        String sessionId = matcher.group(1);
        String next = newToken(sessionId);
        List<?> result = redis.execute(ROTATE, List.of(key(sessionId)),
                sha256(presented), sha256(next), String.valueOf(ttl.toMillis()));
        if (result == null || result.isEmpty()) {
            return new Rotation.Unknown();
        }
        return switch (String.valueOf(result.get(0))) {
            case "ROTATED" -> new Rotation.Rotated(UUID.fromString(String.valueOf(result.get(1))), next);
            case "REUSED" -> new Rotation.Reused(UUID.fromString(String.valueOf(result.get(1))));
            default -> new Rotation.Unknown();
        };
    }

    /** Ends the session the token belongs to (logout, or an account that is gone). */
    public void revoke(String presented) {
        Matcher matcher = FORMAT.matcher(presented);
        if (matcher.matches()) {
            redis.delete(key(matcher.group(1)));
        }
    }

    private static String key(String sessionId) {
        return "auth:session:" + sessionId;
    }

    private static String newToken(String sessionId) {
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        return sessionId + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    /** A plain SHA-256 is enough here: the token has 256 random bits, nothing to brute-force. */
    static String sha256(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
