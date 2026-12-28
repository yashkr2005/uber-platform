package com.uber.common.redis;

import com.uber.common.resilience.Outages;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.lettuce.core.resource.ClientResources;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.types.RedisClientInfo;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RedisConfigIT extends IntegrationTest {

    @Autowired
    ClientResources resources;   // the ones the app's connection is made with
    @Autowired
    CircuitBreaker breaker;
    @Autowired
    StringRedisTemplate app;
    @Autowired
    @AsAdmin
    StringRedisTemplate admin;

    /** However long Redis was away: a second after it is back, so are we. The client's own pauses grow to 30 s. */
    @Test
    void afterALongOutageItIsBackWithinASecond() {
        assertThat(resources.reconnectDelay().createDelay(1).toMillis()).as("the first time").isLessThan(10);
        assertThat(IntStream.rangeClosed(1, 200).mapToLong(attempt -> resources.reconnectDelay().createDelay(attempt).toMillis()))
                .as("pauses in ms").allMatch(ms -> ms >= 0 && ms <= 1_000).anyMatch(ms -> ms >= 500);
    }

    /** A connection can be dead without a word. Whatever comes after most calls have failed gets a new one. */
    @Test
    void afterTheBreakerHasOpenedThereIsANewConnection() {
        app.hasKey("auth:any");
        Set<String> before = connectionsOfTheApp();
        assertThat(before).isNotEmpty();
        breaker.transitionToOpenState();
        try {
            Road.await("the old one is closed", () -> connectionsOfTheApp().stream().noneMatch(before::contains));
        } finally {
            breaker.transitionToClosedState();
        }
        assertThat(app.hasKey("auth:any")).as("and it works").isFalse();
        assertThat(connectionsOfTheApp()).isNotEmpty();
    }

    /** Whoever is waiting for an answer on the old connection is told "try again", and not "we have made a mistake". */
    @Test
    void whatWasOnItsWayFailsLikeInAnyOutage() throws Exception {
        app.hasKey("auth:any");
        admin.execute((RedisCallback<Object>) c -> c.execute("CLIENT", "PAUSE".getBytes(), "400".getBytes()));   // it reads, and answers nobody
        try (ExecutorService phones = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Boolean>> waiting = IntStream.range(0, 20).mapToObj(i -> phones.submit(() -> app.hasKey("auth:any"))).toList();
            Thread.sleep(100);
            breaker.transitionToOpenState();
            for (Future<Boolean> one : waiting) {
                assertThatThrownBy(one::get).cause().isInstanceOfSatisfying(DataAccessException.class, e -> assertThat(Outages.isOutage(e)).as("%s", e).isTrue());
            }
        } finally {
            breaker.transitionToClosedState();
        }
    }

    private Set<String> connectionsOfTheApp() {
        return admin.execute((RedisCallback<List<RedisClientInfo>>) c -> c.serverCommands().getClientList()).stream()
                .filter(client -> "core".equals(client.get("user"))).map(client -> client.get("id")).collect(Collectors.toSet());
    }
}
