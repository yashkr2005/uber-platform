package com.uber.auth.user;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * Looks up the public profile of a user by ID, behind a two-layer
 * cache-penetration shield:
 * <ol>
 *   <li>The Bloom filter: an ID that certainly does not exist is answered
 *       without Redis cache or database work.</li>
 *   <li>A "NULL" marker cached for 60 s: an ID the filter wrongly calls
 *       "maybe" (~0.1%) costs one database query, not one per request.</li>
 * </ol>
 * Found profiles are cached for 5 minutes. If Redis is down, the database
 * answers: slower, never wrong.
 *
 * <p>Counted in the metric {@code user.profile.lookups} by result, not logged:
 * an attack would otherwise turn into a flood of log lines.
 */
@Service
public class UserProfiles {

    private static final String NULL_MARKER = "NULL";
    private static final Duration FOUND_TTL = Duration.ofMinutes(5);
    private static final Duration NOT_FOUND_TTL = Duration.ofSeconds(60);

    private final UserIdBloomFilter bloom;
    private final StringRedisTemplate redis;
    private final UserRepository users;
    private final JsonMapper json;
    private final MeterRegistry meters;

    public UserProfiles(UserIdBloomFilter bloom, StringRedisTemplate redis, UserRepository users,
                        JsonMapper json, MeterRegistry meters) {
        this.bloom = bloom;
        this.redis = redis;
        this.users = users;
        this.json = json;
        this.meters = meters;
    }

    /** What other people may see about a user: first name only, no phone or e-mail. */
    public record PublicProfile(UUID userId, String role, String displayName, String cityId) {
    }

    public Optional<PublicProfile> find(UUID id) {
        if (bloom.check(id) == UserIdBloomFilter.Answer.ABSENT) {
            return result("bloom_rejected", Optional.empty());
        }
        String key = "cache:user:" + id;
        String cached = cacheGet(key);
        if (NULL_MARKER.equals(cached)) {
            return result("null_marker", Optional.empty());
        }
        if (cached != null) {
            try {
                return result("cache_hit", Optional.of(json.readValue(cached, PublicProfile.class)));
            } catch (JacksonException e) {
                // unreadable entry: fall through to the database and overwrite it
            }
        }
        Optional<PublicProfile> profile = users.findByIdAndDeletedAtIsNull(id).map(UserProfiles::toProfile);
        cachePut(key, profile.map(json::writeValueAsString).orElse(NULL_MARKER), profile.isPresent() ? FOUND_TTL : NOT_FOUND_TTL);
        return result(profile.isPresent() ? "db_found" : "db_not_found", profile);
    }

    /** After a change of the account. If Redis does not answer, the old entry lives for up to five minutes. */
    public void forget(UUID id) {
        try {
            redis.delete("cache:user:" + id);
        } catch (DataAccessException ignored) {
            // see above
        }
    }

    private static PublicProfile toProfile(UserEntity user) {
        String firstName = user.getFullName().strip().split("\\s+", 2)[0];
        return new PublicProfile(user.getId(), user.getRole().name(), firstName, user.getCityId());
    }

    private Optional<PublicProfile> result(String outcome, Optional<PublicProfile> profile) {
        meters.counter("user.profile.lookups", "result", outcome).increment();
        return profile;
    }

    private String cacheGet(String key) {
        try {
            return redis.opsForValue().get(key);
        } catch (DataAccessException e) {
            return null;
        }
    }

    private void cachePut(String key, String value, Duration ttl) {
        try {
            redis.opsForValue().set(key, value, ttl);
        } catch (DataAccessException ignored) {
            // the cache is an optimisation; the answer is still correct
        }
    }
}
