package com.uber.auth.user;

import com.uber.auth.AuthProperties;
import com.uber.common.id.UuidV7;
import com.uber.common.resilience.Outages;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A RedisBloom filter ({@code bf:users}) of every live user ID: answers "this ID
 * certainly does not exist" from memory, so a flood of made-up IDs never reaches
 * PostgreSQL. It can say "maybe" for an ID that does not exist (about 0.1% of
 * the time); it never says "no" for one that does, as long as it is complete.
 *
 * <p>Keeping it complete is the hard part, and this class does it:
 * <ul>
 *   <li>Redis runs without persistence, so a restart loses the filter. A missing
 *       filter answers {@link Answer#UNKNOWN} ("ask the database") and starts a
 *       rebuild from PostgreSQL. Treating "missing" as "no" would make every
 *       existing user a 404.</li>
 *   <li>A rebuild fills a new key and swaps it in with RENAME, then adds the IDs
 *       created while it ran (found by their UUIDv7 time).</li>
 *   <li>New users are added with BF.INSERT NOCREATE, which never creates a small
 *       default filter by accident; if the filter is missing, the rebuild picks
 *       the user up from PostgreSQL.</li>
 *   <li>An addition that got no answer (Redis was busy, or the connection broke) is made
 *       again until it works. A filter that has lost one user says "no" about them for
 *       ever. A pod that stops before that is covered by the next one: it adds the users
 *       of the last hour when it starts.</li>
 *   <li>One rebuild at a time across all pods (a Redis lock).</li>
 * </ul>
 */
@Component
public class UserIdBloomFilter {

    private static final Logger log = LoggerFactory.getLogger(UserIdBloomFilter.class);

    static final String KEY = "bf:users";
    private static final String BUILD_KEY = "bf:users:build";
    private static final String LOCK_KEY = "bf:users:rebuild-lock";
    private static final int BATCH = 5_000;

    // Every RedisBloom command runs inside a small Lua script. Redis
    // answers BF.* with RESP3 booleans, which Spring's raw execute() cannot read
    // (BF.INSERT failed silently that way); inside a script the replies are
    // plain integers.

    /** One round trip: -1 when the filter is missing, else BF.EXISTS (0 or 1). */
    private static final RedisScript<Long> CHECK = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 0 then
              return -1
            end
            return redis.call('BF.EXISTS', KEYS[1], ARGV[1])
            """, Long.class);

    /** NOCREATE: if the filter is missing this fails, instead of creating a tiny default filter. */
    private static final RedisScript<Long> ADD = RedisScript.of("""
            redis.call('BF.INSERT', KEYS[1], 'NOCREATE', 'ITEMS', ARGV[1])
            return 1
            """, Long.class);

    private static final RedisScript<Long> RESERVE = RedisScript.of("""
            redis.call('BF.RESERVE', KEYS[1], ARGV[1], ARGV[2])
            return 1
            """, Long.class);

    private static final RedisScript<Long> ADD_MANY = RedisScript.of("""
            redis.call('BF.MADD', KEYS[1], unpack(ARGV))
            return #ARGV
            """, Long.class);

    public enum Answer { ABSENT, MAYBE_PRESENT, UNKNOWN }

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;
    private final AuthProperties.UserBloomFilter config;
    private final AtomicBoolean rebuilding = new AtomicBoolean();
    private final Queue<UUID> missed = new ConcurrentLinkedQueue<>();

    public UserIdBloomFilter(StringRedisTemplate redis, JdbcTemplate jdbc, AuthProperties properties) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.config = properties.userBloomFilter();
    }

    public Answer check(UUID id) {
        try {
            Long result = redis.execute(CHECK, List.of(KEY), id.toString());
            if (result == null || result < 0) {
                rebuildInBackground();
                return Answer.UNKNOWN;
            }
            return result == 1 ? Answer.MAYBE_PRESENT : Answer.ABSENT;
        } catch (DataAccessException e) {
            return Answer.UNKNOWN;   // Redis down: let the database answer
        }
    }

    /** Called before the user's INSERT: if the INSERT fails, this only adds a harmless "maybe". */
    public void add(UUID id) {
        try {
            redis.execute(ADD, List.of(KEY), id.toString());
        } catch (DataAccessException e) {
            if (Outages.isOutage(e)) {
                missed.add(id);
            }   // else the filter is missing, and the next rebuild reads this user from PostgreSQL
        }
    }

    @Scheduled(fixedDelay = 2_000)
    void addMissed() {
        for (int waiting = missed.size(); waiting > 0; waiting--) {   // each once: what fails again is at the end of the queue
            UUID id = missed.poll();
            if (id != null) {
                add(id);
            }
        }
    }

    /**
     * Also opens the connection to Redis before the pod gets requests. Several
     * tries: the first call of a new JVM can take longer than the timeout.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void rebuildIfMissing() {
        for (int i = 0; i < 3; i++) {
            try {
                if (!Boolean.TRUE.equals(redis.hasKey(KEY))) {
                    rebuildInBackground();
                } else {
                    addAll(KEY, jdbc.queryForList("SELECT id FROM users WHERE deleted_at IS NULL AND id >= ?", UUID.class,
                            UuidV7.lowerBound(Instant.now().minus(Duration.ofHours(1)))));
                }
                return;
            } catch (DataAccessException e) {
                log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("user_bloom_check_failed");
            }
        }
    }

    void rebuildInBackground() {
        if (rebuilding.compareAndSet(false, true)) {
            Thread.ofVirtual().name("user-bloom-rebuild").start(() -> {
                try {
                    rebuild();
                } finally {
                    rebuilding.set(false);
                }
            });
        }
    }

    /** Builds the filter from PostgreSQL. Returns false if another pod holds the lock. */
    boolean rebuild() {
        if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(LOCK_KEY, "1", Duration.ofMinutes(10)))) {
            return false;
        }
        long started = System.nanoTime();
        Instant since = Instant.now().minus(Duration.ofMinutes(1));
        try {
            redis.delete(BUILD_KEY);
            redis.execute(RESERVE, List.of(BUILD_KEY), String.valueOf(config.errorRate()), String.valueOf(config.capacity()));

            long count = 0;
            UUID last = new UUID(0, 0);
            List<UUID> ids;
            do {   // keyset pages by primary key: short queries, fine through PgBouncer
                ids = jdbc.queryForList(
                        "SELECT id FROM users WHERE deleted_at IS NULL AND id > ? ORDER BY id LIMIT " + BATCH,
                        UUID.class, last);
                addAll(BUILD_KEY, ids);
                count += ids.size();
                if (!ids.isEmpty()) {
                    last = ids.getLast();
                }
            } while (ids.size() == BATCH);

            redis.rename(BUILD_KEY, KEY);
            // Users created while the copy ran (their UUIDv7 carries the time).
            addAll(KEY, jdbc.queryForList("SELECT id FROM users WHERE deleted_at IS NULL AND id >= ?",
                    UUID.class, UuidV7.lowerBound(since)));

            log.atInfo().addKeyValue("users", count)
                    .addKeyValue("duration_ms", (System.nanoTime() - started) / 1_000_000)
                    .log("user_bloom_rebuilt");
            return true;
        } catch (DataAccessException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("user_bloom_rebuild_failed");
            return false;
        } finally {
            try {
                redis.delete(LOCK_KEY);
            } catch (DataAccessException ignored) {
                // the lock expires on its own after 10 minutes
            }
        }
    }

    /** In chunks of 1,000: Lua's unpack() has a limit on how many values it can spread. */
    private void addAll(String key, List<UUID> ids) {
        for (int from = 0; from < ids.size(); from += 1_000) {
            Object[] chunk = ids.subList(from, Math.min(from + 1_000, ids.size())).stream().map(UUID::toString).toArray();
            redis.execute(ADD_MANY, List.of(key), chunk);
        }
    }
}
