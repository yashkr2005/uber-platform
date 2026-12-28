package com.uber.auth.otp;

import com.uber.auth.AuthProperties;
import com.uber.auth.crypto.PhoneNumbers;
import com.uber.auth.crypto.PiiCipher;
import com.uber.auth.message.Message;
import com.uber.auth.message.MessageQueue;
import com.uber.common.web.ApiException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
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
import java.util.Locale;
import java.util.UUID;
import java.util.function.Function;

/**
 * Six-digit codes that prove something: that a phone number or an e-mail address
 * belongs to the caller, or that the owner of an account agrees.
 *
 * <ol>
 *   <li>{@link #send} makes a code and hands it to {@link MessageQueue}. Limits: 3 per
 *       address in 10 minutes, 10 a day, and a budget per minute for all together (admins have their own), which caps
 *       the bill if bots get through (every SMS costs money, and calling expensive numbers by
 *       the thousand, "SMS pumping", is the main abuse).</li>
 *   <li>{@link #check} counts wrong tries; the fifth deletes the code. {@link #use} also
 *       uses a right one up.</li>
 *   <li>For an address, {@link #prove} swaps the code for a token that works once.
 *       Sign-up needs it.</li>
 * </ol>
 *
 * <p><b>Asking again.</b> People tap "send again", and messages overtake each other. Within 30 s
 * nothing is sent and nothing counted. After that the <em>same</em> code goes out once more,
 * so it does not matter which message is read; only when it has less than half of its time
 * left, there is a new one.
 *
 * <p><b>A request that fails costs nothing:</b> when Kafka or the budget says no, the count is
 * taken back.
 *
 * <p>Redis never holds a readable code or token: the code as an HMAC with the server's
 * key (without it, a million codes are tried in a second) and encrypted for sending
 * it again, the token as a SHA-256. The keys of one address share a hash tag, so each script
 * touches one slot of a Redis Cluster.
 */
@Service
public class Codes {

    private static final Logger log = LoggerFactory.getLogger(Codes.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A code for one purpose is worth nothing for another. */
    public enum Purpose {
        PHONE, EMAIL, PASSWORD_RESET, ADMIN_LOGIN;

        final String tag = name().toLowerCase(Locale.ROOT);
    }

    /**
     * What a code is about, as keyed hashes.
     *
     * @param limits whose limits count: the same for all aliases of a mailbox
     * @param exact  what a right code proves
     */
    public record Subject(String limits, String exact) {
        public static Subject of(String hash) {
            return new Subject(hash, hash);
        }
    }

    /** In seconds. */
    public record Sent(long expiresIn, long resendAfter) {
    }

    public record Proof(String token, Duration expiresIn) {
    }

    private enum Request { SENT, REPEATED, TOO_SOON, LIMITED, BUDGET_EMPTY, QUEUE_DOWN }

    private enum Check { RIGHT, WRONG, LOCKED, NONE }

    /**
     * KEYS: 1 the code, 2 count for the window, 3 count for the day. ARGV: 1 HMAC of a fresh code,
     * 2 the code sealed, 3 what it proves, 4 life ms, 5 pause ms, 6 max per window, 7 window ms, 8 max per day, 9 day ms.
     * First every check, then every change: a refused request must not count.
     */
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> ISSUE = RedisScript.of("""
            local time = redis.call('TIME')
            local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
            local old = redis.call('HMGET', KEYS[1], 'exact', 'sealed', 'sent_at')
            local left = redis.call('PTTL', KEYS[1])
            local same = old[1] == ARGV[3]
            if same and now - tonumber(old[3]) < tonumber(ARGV[5]) then
              return {'TOO_SOON', '', string.format('%d', left), string.format('%d', tonumber(ARGV[5]) - now + tonumber(old[3])), ''}
            end
            for i = 2, 3 do
              if tonumber(redis.call('GET', KEYS[i]) or '0') >= tonumber(ARGV[2 + 2 * i]) then
                return {'LIMITED'}
              end
            end
            for i = 2, 3 do
              if redis.call('INCR', KEYS[i]) == 1 then
                redis.call('PEXPIRE', KEYS[i], ARGV[3 + 2 * i])
              end
            end
            local stamp = string.format('%d', now)
            if same and left >= tonumber(ARGV[4]) / 2 then
              redis.call('HSET', KEYS[1], 'sent_at', stamp)
              return {'REPEATED', old[2], string.format('%d', left), stamp, old[3]}
            end
            redis.call('DEL', KEYS[1])
            redis.call('HSET', KEYS[1], 'mac', ARGV[1], 'sealed', ARGV[2], 'exact', ARGV[3], 'attempts', 0, 'sent_at', stamp)
            redis.call('PEXPIRE', KEYS[1], ARGV[4])
            return {'SENT', ARGV[2], ARGV[4], stamp, ''}
            """, List.class);

    /** Takes back what ISSUE did, if nobody has asked since. ARGV: 1 its stamp, 2 the stamp before, or empty for a fresh code. */
    private static final RedisScript<Long> UNDO = RedisScript.of("""
            if redis.call('HGET', KEYS[1], 'sent_at') ~= ARGV[1] then
              return 0
            end
            if ARGV[2] == '' then
              redis.call('DEL', KEYS[1])
            else
              redis.call('HSET', KEYS[1], 'sent_at', ARGV[2])
            end
            for i = 2, 3 do
              if tonumber(redis.call('GET', KEYS[i]) or '0') > 0 then
                redis.call('DECR', KEYS[i])
              end
            end
            return 1
            """, Long.class);

    /**
     * KEYS: 1 the code, 2 the proof. ARGV: 1 HMAC of the typed code, 2 max tries, 3 'use' or 'keep',
     * 4 hash of a new proof or empty, 5 its life ms.
     * Comparing HMACs is not constant-time, which is fine: timing could only reveal bytes of
     * an HMAC under a key the caller does not have.
     */
    private static final RedisScript<String> CHECK = RedisScript.of("""
            local mac = redis.call('HGET', KEYS[1], 'mac')
            if not mac then
              return 'NONE'
            end
            if mac == ARGV[1] then
              if ARGV[3] == 'use' then
                redis.call('DEL', KEYS[1])
              end
              if ARGV[4] ~= '' then
                redis.call('SET', KEYS[2], ARGV[4], 'PX', ARGV[5])
              end
              return 'RIGHT'
            end
            if redis.call('HINCRBY', KEYS[1], 'attempts', 1) >= tonumber(ARGV[2]) then
              redis.call('DEL', KEYS[1])
              return 'LOCKED'
            end
            return 'WRONG'
            """, String.class);

    /** Deletes the proof only when the token matches: a wrong guess cannot burn the real one. */
    private static final RedisScript<Long> CONSUME = RedisScript.of("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              redis.call('DEL', KEYS[1])
              return 1
            end
            return 0
            """, Long.class);

    /** INCR with an expiry set in the same step: a crash in between must not leave a counter for ever. */
    private static final RedisScript<Long> COUNT = RedisScript.of("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then
              redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);

    private final StringRedisTemplate redis;
    private final PhoneNumbers hasher;
    private final PiiCipher cipher;
    private final MessageQueue queue;
    private final AuthProperties.Otp config;
    private final MeterRegistry meters;

    public Codes(StringRedisTemplate redis, PhoneNumbers hasher, PiiCipher cipher, MessageQueue queue, AuthProperties properties, MeterRegistry meters) {
        this.redis = redis;
        this.hasher = hasher;
        this.cipher = cipher;
        this.queue = queue;
        this.config = properties.otp();
        this.meters = meters;
        for (Purpose purpose : Purpose.values()) {   // all from the start: a graph shows 0, not a gap
            for (Request result : Request.values()) {
                count(purpose, result);
            }
            for (Check result : Check.values()) {
                count(purpose, result);
            }
        }
    }

    /**
     * @param message the message for a code
     * @throws ApiException 429 OTP_RATE_LIMITED, 503 OTP_UNAVAILABLE
     */
    public Sent send(Purpose purpose, Subject subject, Function<String, Message> message) {
        String fresh = "%06d".formatted(RANDOM.nextInt(1_000_000));
        UUID owner = UUID.nameUUIDFromBytes(key(purpose, subject, "code").getBytes(StandardCharsets.UTF_8));
        List<String> keys = List.of(key(purpose, subject, "code"), key(purpose, subject, "sends"), key(purpose, subject, "sends-day"));
        List<?> answer = redis.execute(ISSUE, keys, mac(purpose, subject, fresh),
                Base64.getEncoder().encodeToString(cipher.encrypt(fresh, owner)), subject.exact(),
                millis(config.codeTtl()), millis(config.resendAfter()),
                String.valueOf(config.sendsPerAddress()), millis(config.sendWindow()),
                String.valueOf(config.sendsPerAddressPerDay()), millis(Duration.ofDays(1)));
        Request result = Request.valueOf(String.valueOf(answer.getFirst()));
        if (result == Request.TOO_SOON) {
            count(purpose, result).increment();
            return new Sent(seconds(answer.get(2)), seconds(answer.get(3)));
        }
        if (result == Request.LIMITED) {
            count(purpose, result).increment();
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "OTP_RATE_LIMITED", "Too many codes for this address; try again later");
        }

        String stamp = String.valueOf(answer.get(3));
        String before = String.valueOf(answer.get(4));
        long minute = Instant.now().getEpochSecond() / 60;
        // Admins have a budget of their own, and it takes their password to touch it: when bots have used up the other one,
        // the people who could do something against them still get in.
        boolean admin = purpose == Purpose.ADMIN_LOGIN;
        Long sent = redis.execute(COUNT, List.of((admin ? "otp:budget:admin:" : "otp:budget:") + minute), millis(Duration.ofMinutes(2)));
        if (sent != null && sent > (admin ? config.adminSendsPerMinute() : config.sendsPerMinute())) {
            undo(keys, stamp, before);
            count(purpose, Request.BUDGET_EMPTY).increment();
            log.atWarn().log("otp_global_budget_exhausted");
            throw unavailable();
        }
        String code = cipher.decrypt(Base64.getDecoder().decode(String.valueOf(answer.get(1))), owner);
        long life = Long.parseLong(String.valueOf(answer.get(2)));
        try {
            queue.send(message.apply(code), Duration.ofMillis(life));
        } catch (MessageQueue.Unavailable | DataAccessException e) {
            undo(keys, stamp, before);
            count(purpose, Request.QUEUE_DOWN).increment();
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("otp_not_queued");
            throw unavailable();
        }
        count(purpose, result).increment();
        log.atInfo().addKeyValue("purpose", purpose).addKeyValue("repeated", result == Request.REPEATED).log("otp_sent");
        return new Sent(life / 1000, config.resendAfter().toSeconds());
    }

    /** Uses the code up and gives a token for it, to be shown when the address is needed. */
    public Proof prove(Purpose purpose, Subject subject, String code) {
        String token = randomToken();
        check(purpose, subject, code, "use", proof(subject, token));
        return new Proof(token, config.verificationTtl());
    }

    /** Fails unless the code is right, and leaves it as it is. For work that may still say "try again". */
    public void check(Purpose purpose, Subject subject, String code) {
        check(purpose, subject, code, "keep", "");
    }

    /** Fails unless the code is right. Of two requests with the same code, one gets through. */
    public void use(Purpose purpose, Subject subject, String code) {
        check(purpose, subject, code, "use", "");
    }

    /** @throws ApiException 401 INVALID_CODE, 429 TOO_MANY_ATTEMPTS, 400 CODE_EXPIRED */
    private void check(Purpose purpose, Subject subject, String code, String mode, String proof) {
        String answer = redis.execute(CHECK, List.of(key(purpose, subject, "code"), key(purpose, subject, "verified")),
                mac(purpose, subject, code), String.valueOf(config.maxAttempts()), mode, proof, millis(config.verificationTtl()));
        Check result = Check.valueOf(answer);
        if (result != Check.RIGHT || mode.equals("use")) {
            count(purpose, result).increment();
        }
        switch (result) {
            case RIGHT -> log.atInfo().addKeyValue("purpose", purpose).log("otp_verified");
            case WRONG -> throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CODE", "The code is not correct");
            case LOCKED -> {
                log.atInfo().addKeyValue("purpose", purpose).log("otp_locked");
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_ATTEMPTS", "Too many wrong codes; request a new one");
            }
            case NONE -> throw new ApiException(HttpStatus.BAD_REQUEST, "CODE_EXPIRED", "There is no active code; request a new one");
        }
    }

    /** True while {@link #consumeProof} would work. Uses nothing up. */
    public boolean isProven(Purpose purpose, Subject subject, String token) {
        return token != null && token.length() <= 128
                && proof(subject, token).equals(redis.opsForValue().get(key(purpose, subject, "verified")));
    }

    /** True once: when the token is the one given for this address and has not expired. */
    public boolean consumeProof(Purpose purpose, Subject subject, String token) {
        if (token == null || token.length() > 128) {
            return false;
        }
        Long consumed = redis.execute(CONSUME, List.of(key(purpose, subject, "verified")), proof(subject, token));
        return consumed != null && consumed == 1;
    }

    private void undo(List<String> keys, String stamp, String before) {
        try {
            redis.execute(UNDO, keys, stamp, before);
        } catch (DataAccessException e) {
            // Redis has just gone as well. The count expires in ten minutes.
        }
    }

    private Counter count(Purpose purpose, Request result) {
        return Counter.builder("auth.codes.requests").description("Requests for a code by result")
                .tag("purpose", purpose.tag).tag("result", result.name().toLowerCase(Locale.ROOT)).register(meters);
    }

    private Counter count(Purpose purpose, Check result) {
        return Counter.builder("auth.codes.checks").description("Typed codes by result")
                .tag("purpose", purpose.tag).tag("result", result.name().toLowerCase(Locale.ROOT)).register(meters);
    }

    private static String key(Purpose purpose, Subject subject, String part) {
        return "otp:{" + subject.limits() + "}:" + purpose.tag + ":" + part;
    }

    /** Bound to purpose and address: the same code for another one has another MAC. */
    private String mac(Purpose purpose, Subject subject, String code) {
        return hasher.hash("otp:" + purpose.tag + ":" + subject.exact() + ":" + code);
    }

    private static String proof(Subject subject, String token) {
        return sha256(subject.exact() + ":" + token);
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "OTP_UNAVAILABLE", "Codes are temporarily unavailable; try again shortly");
    }

    private static String millis(Duration time) {
        return String.valueOf(time.toMillis());
    }

    private static long seconds(Object millis) {
        return Math.ceilDiv(Long.parseLong(String.valueOf(millis)), 1000L);
    }

    static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
