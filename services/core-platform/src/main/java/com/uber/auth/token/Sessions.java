package com.uber.auth.token;

import com.uber.auth.AuthProperties;
import com.uber.common.background.RedisRounds;
import com.uber.gateway.GatewayClient;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ends every login of a user at once: after a new password, a ban, "log out
 * everywhere" or the deletion of the account.
 *
 * <p>An access token is valid for 15 minutes without asking anybody. That is what makes it
 * fast, and why a stolen one kept working after a ban. So each user has a number, the
 * generation of their logins ({@code users.session_generation}), and each token says to
 * which it belongs. Raising the number ends all of them:
 * <ul>
 *   <li>a refresh compares with Postgres, always;</li>
 *   <li>a request compares with a note in Redis ({@code auth:gen:{<user>}}), which exists only
 *       for users whose logins ended in the last quarter of an hour. Older tokens have expired
 *       by themselves;</li>
 *   <li>the socket is closed by the gateway, which is told at once, and compares with
 *       the same note when a phone connects and every 20 s after that.</li>
 * </ul>
 *
 * <p>While Redis is away, access tokens are not compared: better a banned user for some
 * minutes than nobody at all. Admins are checked in Postgres on every call (AdminAccess).
 * When Redis is back, the notes are written again from Postgres within seconds.
 */
@Component
public class Sessions {

    private static final Logger log = LoggerFactory.getLogger(Sessions.class);
    private static final Duration CLOCKS_DIFFER = Duration.ofMinutes(1);

    public enum Why { PASSWORD_CHANGED, PASSWORD_RESET, SIGNED_OUT, SUSPENDED, BLOCKED, DELETED }

    /** The logins before this generation are over; {@link #announce} it after the transaction. */
    public record Ended(UUID userId, long generation, Why why) {
    }

    private record Row(UUID id, long generation) {
    }

    /** Never back to a smaller number: two changes at the same moment may arrive in the wrong order. */
    private static final RedisScript<Long> NOTE = RedisScript.of("""
            local known = tonumber(redis.call('GET', KEYS[1]) or '-1')
            if known < tonumber(ARGV[1]) then
              redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            end
            return 1
            """, Long.class);

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final RedisRounds rounds;
    private final GatewayClient gateway;
    private final MeterRegistry meters;
    private final Duration tokenLife;
    private final AtomicBoolean noteMissing = new AtomicBoolean();

    public Sessions(JdbcClient jdbc, StringRedisTemplate redis, RedisRounds rounds, GatewayClient gateway, MeterRegistry meters,
                    AuthProperties properties) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.rounds = rounds;
        this.gateway = gateway;
        this.meters = meters;
        this.tokenLife = properties.accessTokenTtl().plus(CLOCKS_DIFFER);
        for (Why why : Why.values()) {
            count(why);
        }
    }

    /** In the transaction of what is the reason: either both happen or neither. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Ended end(UUID userId, Why why) {
        long generation = jdbc.sql("""
                        UPDATE users SET session_generation = session_generation + 1, sessions_ended_at = now(), version = version + 1
                        WHERE id = :id RETURNING session_generation""")
                .param("id", userId).query(Long.class).single();
        return new Ended(userId, generation, why);
    }

    /** After the commit. Never fails: what does not get through now is repeated by {@link #repair} and by the gateway's own check. */
    public void announce(Ended ended) {
        count(ended.why()).increment();
        try {
            note(ended.userId(), ended.generation());
        } catch (DataAccessException e) {
            noteMissing.set(true);
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("ended_sessions_not_noted_will_retry");
        }
        gateway.endSession(ended.userId(), ended.generation());
        log.atInfo().addKeyValue("user_id", ended.userId()).addKeyValue("why", ended.why()).log("sessions_ended");
    }

    /** Is a token of this generation worthless by now? "No" while Redis is away. */
    public boolean isOver(String userId, long generation) {
        try {
            String current = redis.opsForValue().get(key(userId));
            return current != null && Long.parseLong(current) > generation;
        } catch (DataAccessException e) {
            return false;
        }
    }

    /** Redis forgets everything when it restarts. */
    @Scheduled(fixedDelay = 2, timeUnit = TimeUnit.SECONDS)
    void repair() {
        if (noteMissing.getAndSet(false)) {
            try {
                noteAll();
            } catch (DataAccessException e) {
                noteMissing.set(true);
            }
        }
        rounds.run("auth:gen:checked", Duration.ofMinutes(1), this::noteAll);
    }

    boolean noteAll() {
        jdbc.sql("SELECT id, session_generation AS generation FROM users WHERE sessions_ended_at > now() - :life * interval '1 second'")
                .param("life", tokenLife.toSeconds()).query(Row.class).list()
                .forEach(row -> note(row.id(), row.generation()));
        return true;
    }

    private void note(UUID userId, long generation) {
        redis.execute(NOTE, List.of(key(userId.toString())), String.valueOf(generation), String.valueOf(tokenLife.toMillis()));
    }

    /** location-gateway reads it too (internal/registry). The same hash tag as ws:conn:{user}: it reads both in one script. */
    private static String key(String userId) {
        return "auth:gen:{" + userId + "}";
    }

    private Counter count(Why why) {
        return Counter.builder("auth.sessions.ended").description("Users whose logins were all ended, by reason")
                .tag("why", why.name().toLowerCase(Locale.ROOT)).register(meters);
    }
}
