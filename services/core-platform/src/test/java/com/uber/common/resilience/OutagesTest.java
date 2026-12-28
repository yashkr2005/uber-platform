package com.uber.common.resilience;

import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;

import static org.assertj.core.api.Assertions.assertThat;

class OutagesTest {

    @Test
    void whatIsDifferentInAMomentIsAnOutage() {
        for (String busy : new String[]{"OOM command not allowed when used memory > 'maxmemory'.", "LOADING Redis is loading the dataset in memory",
                "ERR Error running script: @user_script:3: OOM command not allowed when used memory > 'maxmemory'.", "READONLY You can't write against a read only replica."}) {
            assertThat(Outages.isOutage(new RedisSystemException("Error in execution", new RedisCommandExecutionException(busy)))).as(busy).isTrue();
        }
        assertThat(Outages.isOutage(new IllegalStateException(new RedisConnectionFailureException("refused")))).as("inside of another one").isTrue();
        assertThat(Outages.isOutage(new CannotAcquireLockException("deadlock detected"))).isTrue();
        for (String closed : new String[]{"Connection closed", "Connection is closed", "Currently not connected. Commands are rejected."}) {
            assertThat(Outages.isOutage(new RedisSystemException("Redis exception", new RedisException(closed)))).as(closed).isTrue();
        }
    }

    @Test
    void aMistakeIsNot() {
        assertThat(Outages.isOutage(new RedisSystemException("Error in execution", new RedisCommandExecutionException("WRONGTYPE Operation against a key")))).isFalse();
        assertThat(Outages.isOutage(new RedisSystemException("Error in execution", new RedisCommandExecutionException("ERR unknown command 'ROOM'")))).isFalse();
        assertThat(Outages.isOutage(new RedisSystemException("Redis exception", new RedisException("Cannot encode the key")))).isFalse();
        assertThat(Outages.isOutage(new DataIntegrityViolationException("duplicate key"))).isFalse();
    }
}
