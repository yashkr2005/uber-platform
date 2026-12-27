package com.uber.common.redis;

import com.uber.support.IntegrationTest;
import io.lettuce.core.resource.ClientResources;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class RedisConfigIT extends IntegrationTest {

    @Autowired
    ClientResources resources;   // the ones the app's connection is made with

    /** However long Redis was away: a second after it is back, so are we. The client's own pauses grow to 30 s. */
    @Test
    void afterALongOutageItIsBackWithinASecond() {
        assertThat(resources.reconnectDelay().createDelay(1).toMillis()).as("the first time").isLessThan(10);
        assertThat(IntStream.rangeClosed(1, 200).mapToLong(attempt -> resources.reconnectDelay().createDelay(attempt).toMillis()))
                .as("pauses in ms").allMatch(ms -> ms >= 0 && ms <= 1_000).anyMatch(ms -> ms >= 500);
    }
}
