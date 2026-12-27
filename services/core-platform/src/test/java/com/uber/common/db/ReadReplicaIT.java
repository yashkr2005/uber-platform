package com.uber.common.db;

import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Account;
import com.uber.support.TestApi.Answer;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static com.uber.support.Road.await;
import static org.assertj.core.api.Assertions.assertThat;

/** With a real copy, fed by streaming replication: it answers, falls behind, disappears and comes back. */
class ReadReplicaIT extends IntegrationTest {

    @Autowired
    ReadReplica replica;
    @Autowired
    Road road;
    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    @Autowired
    MeterRegistry meters;
    @Value("${local.server.port}")
    int port;

    TestApi api;
    Account rider;

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
        api = new TestApi(port, redis);
        rider = road.login(road.rider());
        await("the copy is in use", () -> inUse(UUID.randomUUID()));
    }

    @AfterEach
    void theCopyFollowsAgain() throws Exception {
        if (!REPLICA.isRunning() || !Boolean.TRUE.equals(REPLICA.getCurrentContainerInfo().getState().getRunning())) {
            REPLICA.getDockerClient().startContainerCmd(REPLICA.getContainerId()).exec();
        }
        await("the copy answers", () -> {
            try {
                return sql("SELECT pg_wal_replay_resume()").getExitCode() == 0;
            } catch (Exception e) {
                return false;
            }
        });
    }

    private org.testcontainers.containers.Container.ExecResult sql(String sql) throws Exception {
        return REPLICA.execInContainer("psql", "-U", USER, "-d", DB, "-c", sql);
    }

    /** Where a read about this user goes: only a copy says yes. */
    private boolean inUse(UUID user) {
        return replica.read(user, db -> db.sql("SELECT pg_is_in_recovery()").query(Boolean.class).single());
    }

    @Test
    void historyComesFromTheCopyAndNobodyCanWriteThere() {
        double before = count("replica");
        assertThat(api.get("/api/v1/me/trips", rider.token()).status()).isEqualTo(200);
        assertThat(count("replica")).isEqualTo(before + 1);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> replica.read(rider.id(), db -> {
            if (db.sql("SELECT pg_is_in_recovery()").query(Boolean.class).single()) {
                db.sql("DELETE FROM payment_webhooks").update();
            }
            throw new IllegalStateException("not reached on the copy");
        })).hasMessageNotContaining("deleted");
    }

    /** The copy stands still, and a trip is booked: whoever booked it sees it at once, everybody else a little later. */
    @Test
    void whoeverChangedSomethingSeesIt() throws Exception {
        UUID other = UUID.randomUUID();
        assertThat(sql("SELECT pg_wal_replay_pause()").getExitCode()).isZero();
        UUID trip = road.book(rider.id()).tripId();
        Answer mine = api.get("/api/v1/me/trips", rider.token());
        assertThat(mine.text()).as("not from the copy, which does not know it").contains(trip.toString());
        await("too far behind for everybody", () -> !inUse(other));
        assertThat(api.get("/api/v1/me/trips", rider.token()).text()).contains(trip.toString());
        sql("SELECT pg_wal_replay_resume()");
        await("caught up", () -> inUse(other));
        await("also for the one who has booked", () -> inUse(rider.id()));
        assertThat(api.get("/api/v1/me/trips", rider.token()).text()).contains(trip.toString());
    }

    /** The definition of done: without the copy, history works, and so do bookings. */
    @Test
    void withoutTheCopyTheMainDatabaseAnswers() {
        UUID trip = road.book(rider.id()).tripId();
        REPLICA.getDockerClient().stopContainerCmd(REPLICA.getContainerId()).withTimeout(1).exec();
        for (int i = 0; i < 20; i++) {
            long started = System.nanoTime();
            Answer answer = api.get("/api/v1/me/trips", rider.token());
            assertThat(answer.status()).as(answer.text()).isEqualTo(200);
            assertThat(answer.text()).contains(trip.toString());
            assertThat((System.nanoTime() - started) / 1_000_000).as("Envoy gives up after 2.5 s").isLessThan(2_500);
        }
        assertThat(road.book(road.rider())).isNotNull();
        // Otherwise a read that began before that can still wait for a connection, get one from the copy that is
        // back, and look like "in use again" while the next read rightly goes to the main database.
        await("the outage was noticed", () -> !inUse(UUID.randomUUID()));
        REPLICA.getDockerClient().startContainerCmd(REPLICA.getContainerId()).exec();
        for (int i = 0; i < 4 && !eventually(() -> inUse(UUID.randomUUID())); i++) {
            // PgBouncer waits up to 15 s before it tries a server again that was away
        }
        assertThat(inUse(UUID.randomUUID())).isTrue();
    }

    private static boolean eventually(java.util.function.BooleanSupplier done) {
        try {
            await("", done);
            return true;
        } catch (AssertionError e) {
            return false;
        }
    }

    /** What the copy was there for must not fall on the main database all at once. */
    @Test
    void onlyAFewReadsAtATimeGoToTheMainDatabase() throws Exception {
        sql("SELECT pg_wal_replay_pause()");
        road.book(road.rider());
        await("too far behind", () -> !inUse(UUID.randomUUID()));
        AtomicInteger together = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();
        CountDownLatch end = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 30; i++) {
                pool.execute(() -> {
                    try {
                        replica.read(UUID.randomUUID(), db -> {
                            most.accumulateAndGet(together.incrementAndGet(), Math::max);
                            try {
                                end.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            return together.decrementAndGet();
                        });
                    } catch (com.uber.common.web.ApiException e) {
                        assertThat(e.code()).isEqualTo("HISTORY_BUSY");
                        refused.incrementAndGet();
                    }
                });
            }
            try {
                await("the rest is turned away", () -> refused.get() == 25);
            } finally {
                end.countDown();   // else a failure would never end: the pool waits for its threads
            }
        }
        assertThat(most).hasValue(5);
    }

    /** Nobody knows whether this user has just changed something. */
    @Test
    void withoutRedisTheMainDatabaseAnswers() {
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            assertThat(inUse(UUID.randomUUID())).isFalse();
        } finally {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
    }

    private double count(String result) {
        return meters.counter("replica.reads", "result", result).count();
    }
}
