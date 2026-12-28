package com.uber.auth.token;

import com.uber.auth.AuthProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Long-lived refresh tokens, rotated on every use, with reuse detection.
 *
 * <p>A login starts a <em>session</em> ("token family"). Each refresh swaps the
 * token for a new one in the same session. Redis keeps one hash per session,
 * {@code auth:session:<id>}, holding the user, the generation of their logins
 * (see {@link Sessions}), the SHA-256 of the one valid
 * token ({@code current}) and, for the grace window below, the previous one.
 * Redis never holds a usable token.
 *
 * <p>If a token that was already swapped shows up again, someone else has a
 * copy: the real app and a thief cannot both hold the current token. Then the
 * whole session is deleted, so the thief's newer token dies too and the user
 * must log in again. (Only rejecting the replay would leave whichever of the
 * two refreshed first with a valid session.)
 *
 * <p><b>Grace window.</b> An app waking up often sends two or three requests at
 * once; all get 401 (access token expired) and all refresh with the same token.
 * Without a grace window the second refresh looks like theft and logs the user
 * out. So for {@code refresh-reuse-grace} (a minute) after a swap, the previous
 * token gets <em>the same</em> new token instead: the app ends up with one valid
 * token whichever answer it keeps. The swap and the grace data are written by
 * one Lua script, so a parallel refresh sees either the old state or the
 * complete new one; no waiting or retrying is needed.
 *
 * <p>To give out the same token without storing it, the swap stores it
 * encrypted (AES-256-GCM) with a key derived from the <em>previous token
 * itself</em>. Only someone who presents that token can open it, and Redis
 * holds only its SHA-256, from which the key cannot be computed.
 *
 * <p>The price: for a minute a copied previous token works too. It does not hide a
 * theft for long: the thief and the app then share one token, and whichever
 * swaps it first makes the other's next refresh a reuse, which ends the session.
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

    /** Label for deriving the sealing key: a key made for this one purpose. */
    private static final byte[] SEALING_LABEL = "uber-platform/refresh-grace/v1".getBytes(StandardCharsets.UTF_8);
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private static final RedisScript<Long> START = RedisScript.of("""
            redis.call('HSET', KEYS[1], 'user', ARGV[1], 'current', ARGV[2], 'gen', ARGV[4])
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return 1
            """, Long.class);

    /**
     * Swap the current token for a new one; or, within the grace window, answer
     * the previous token with the new one again; or revoke the session on reuse.
     * ARGV: 1 hash of the presented token, 2 hash of the new one, 3 session TTL ms,
     * 4 the new token sealed with the presented one, 5 grace window ms.
     * The clock is Redis' own (TIME), the same for every pod.
     */
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> ROTATE = RedisScript.of("""
            local session = redis.call('HMGET', KEYS[1], 'user', 'current', 'previous', 'rotated_at', 'sealed', 'gen')
            if not session[1] then
              return {'UNKNOWN'}
            end
            local time = redis.call('TIME')
            local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
            if session[2] == ARGV[1] then
              redis.call('HSET', KEYS[1], 'current', ARGV[2], 'previous', ARGV[1],
                         'rotated_at', string.format('%d', now), 'sealed', ARGV[4])
              redis.call('PEXPIRE', KEYS[1], ARGV[3])
              return {'ROTATED', session[1], session[6] or '0'}
            end
            if session[3] == ARGV[1] and now - tonumber(session[4]) <= tonumber(ARGV[5]) then
              return {'CONCURRENT', session[1], session[6] or '0', session[5]}
            end
            redis.call('DEL', KEYS[1])
            return {'REUSED', session[1]}
            """, List.class);

    private final StringRedisTemplate redis;
    private final Duration ttl;
    private final Duration grace;

    public RefreshTokens(StringRedisTemplate redis, AuthProperties properties) {
        this.redis = redis;
        this.ttl = properties.refreshTokenTtl();
        this.grace = properties.refreshReuseGrace();
    }

    public sealed interface Rotation {
        /** The token was swapped: {@code newToken} is now the only valid one. */
        record Rotated(UUID userId, long generation, String newToken) implements Rotation {
        }

        /** A parallel refresh swapped this token moments ago: here is the token it got. */
        record Concurrent(UUID userId, long generation, String newToken) implements Rotation {
        }

        /** An old token, outside the grace window: the session has been ended. */
        record Reused(UUID userId) implements Rotation {
        }

        record Unknown() implements Rotation {
        }
    }

    /** Starts a new session for a login and returns its first token. */
    public String start(UUID userId, long generation) {
        String sessionId = UUID.randomUUID().toString();
        String token = newToken(sessionId);
        redis.execute(START, List.of(key(sessionId)), userId.toString(), sha256(token), String.valueOf(ttl.toMillis()),
                String.valueOf(generation));
        return token;
    }

    /** Whose session this is, before anything is changed. */
    public record Session(UUID userId, long generation) {
    }

    /** Says nothing about whether the token is still good: that is {@link #rotate}'s decision. Empty: there is no such session. */
    public Optional<Session> session(String presented) {
        Matcher matcher = FORMAT.matcher(presented);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        List<Object> found = redis.opsForHash().multiGet(key(matcher.group(1)), List.of("user", "gen"));
        return found.getFirst() == null ? Optional.empty()
                : Optional.of(new Session(UUID.fromString(found.getFirst().toString()), found.get(1) == null ? 0 : Long.parseLong(found.get(1).toString())));
    }

    public Rotation rotate(String presented) {
        Matcher matcher = FORMAT.matcher(presented);
        if (!matcher.matches()) {
            return new Rotation.Unknown();
        }
        String sessionId = matcher.group(1);
        String next = newToken(sessionId);
        List<?> result = redis.execute(ROTATE, List.of(key(sessionId)),
                sha256(presented), sha256(next), String.valueOf(ttl.toMillis()),
                seal(next, presented, sessionId), String.valueOf(grace.toMillis()));
        if (result == null || result.isEmpty()) {
            return new Rotation.Unknown();
        }
        return switch (String.valueOf(result.get(0))) {
            case "ROTATED" -> new Rotation.Rotated(UUID.fromString(String.valueOf(result.get(1))), generation(result), next);
            case "CONCURRENT" -> open(String.valueOf(result.get(3)), presented, sessionId)
                    .<Rotation>map(token -> new Rotation.Concurrent(UUID.fromString(String.valueOf(result.get(1))), generation(result), token))
                    .orElseGet(Rotation.Unknown::new);
            case "REUSED" -> new Rotation.Reused(UUID.fromString(String.valueOf(result.get(1))));
            default -> new Rotation.Unknown();
        };
    }

    private static long generation(List<?> result) {
        return Long.parseLong(String.valueOf(result.get(2)));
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

    // --- Sealing the new token for the grace window ------------------------------

    /**
     * HMAC-SHA256 keyed with the token: a 256-bit key that needs the token itself.
     * It must not be the SHA-256 that Redis stores, or Redis alone could open it.
     */
    static byte[] sealingKey(String token) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(SEALING_LABEL);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    /** AES-256-GCM, a fresh 12-byte IV each time; the session id is bound in as associated data. */
    static String seal(String next, String presented, String sessionId) {
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(sealingKey(presented), "AES"), new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(sessionId.getBytes(StandardCharsets.UTF_8));
            byte[] sealed = cipher.doFinal(next.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(ByteBuffer.allocate(IV_BYTES + sealed.length).put(iv).put(sealed).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM unavailable", e);
        }
    }

    /** Empty if the data was changed, belongs to another session, or the token does not fit. */
    static Optional<String> open(String sealed, String presented, String sessionId) {
        try {
            byte[] data = Base64.getUrlDecoder().decode(sealed);
            if (data.length <= IV_BYTES) {
                return Optional.empty();
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(sealingKey(presented), "AES"),
                    new GCMParameterSpec(TAG_BITS, data, 0, IV_BYTES));
            cipher.updateAAD(sessionId.getBytes(StandardCharsets.UTF_8));
            return Optional.of(new String(cipher.doFinal(data, IV_BYTES, data.length - IV_BYTES), StandardCharsets.UTF_8));
        } catch (AEADBadTagException | IllegalArgumentException e) {
            return Optional.empty();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM unavailable", e);
        }
    }
}
