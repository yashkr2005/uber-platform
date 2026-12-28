package com.uber.auth.user;

import com.uber.support.AuthPropertiesFixture;
import com.uber.support.TestKeys;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** A user whom the filter does not know is told for ever that they do not exist. */
class UserIdBloomFilterTest {

    private final List<Object> added = new ArrayList<>();
    private RuntimeException failure;

    private final StringRedisTemplate redis = new StringRedisTemplate() {
        @Override
        public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            if (failure != null) {
                throw failure;
            }
            added.add(args[0]);
            return null;
        }
    };
    private final UserIdBloomFilter filter = new UserIdBloomFilter(redis, mock(JdbcTemplate.class), AuthPropertiesFixture.with(TestKeys.generate()));

    @Test
    void whoSignedUpWhileRedisWasAwayIsAddedLater() {
        UUID one = UUID.randomUUID();
        UUID two = UUID.randomUUID();
        failure = new RedisConnectionFailureException("no answer");
        filter.add(one);
        filter.add(two);
        filter.addMissed();
        assertThat(added).isEmpty();
        failure = null;
        filter.addMissed();
        assertThat(added).containsExactlyInAnyOrder(one.toString(), two.toString());
        filter.addMissed();
        assertThat(added).as("once").hasSize(2);
    }

    /** The rebuild reads them all from Postgres. */
    @Test
    void withoutAFilterThereIsNothingToRemember() {
        failure = new RedisSystemException("ERR not found", null);
        filter.add(UUID.randomUUID());
        failure = null;
        filter.addMissed();
        assertThat(added).isEmpty();
    }
}
