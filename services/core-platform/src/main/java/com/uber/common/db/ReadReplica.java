package com.uber.common.db;

import com.uber.common.resilience.Outages;
import com.uber.common.web.ApiException;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Long lists of the past (trips, receipts, earnings) are read from a copy of the
 * database, so that they never slow down a booking.
 *
 * <p><b>Whoever has just changed something sees it.</b> The copy is a little behind, usually
 * milliseconds. Whoever changes data calls {@link #changed}, which writes the time to
 * Redis. Every second each pod finds out up to which moment the copy has everything. A
 * read goes there only if that moment is after the user's last change, and not long ago.
 *
 * <p><b>Without the copy</b> (down, too far behind, or Redis cannot tell) the main database
 * answers, but only a few such reads at a time. If all of them went there at once, the
 * failure of a copy that exists to protect bookings would bring the bookings down.
 */
@Component
public class ReadReplica {

    private static final Logger log = LoggerFactory.getLogger(ReadReplica.class);
    private static final String CHANGED = "changed:{";

    /**
     * Settings under {@code uber.replica}.
     *
     * @param url             empty: there is no copy, the main database answers
     * @param maxLag          with a copy further behind, the main database answers
     * @param mainParallel    so many of these reads at a time go to the main database
     */
    @ConfigurationProperties("uber.replica")
    public record Settings(String url, int poolSize, Duration maxLag, int mainParallel) {
    }

    /** At this moment, the main database had written its log up to this position. */
    private record Mark(long atMs, long position) {
    }

    /** Works out from the positions in the log up to which moment the copy has everything. For one thread only. */
    static final class Progress {
        static final long SAME_AS_BEFORE = -1;
        static final long UNKNOWN = 0;
        private final Deque<Mark> marks = new ArrayDeque<>();
        private long last;

        void mainHasWritten(long atMs, long position) {
            marks.addLast(new Mark(atMs, position));
            if (marks.size() > 120) {
                marks.removeFirst();
            }
        }

        /** @return the moment, {@link #SAME_AS_BEFORE} or {@link #UNKNOWN} */
        long copyHasRead(long position) {
            // After a crash, a copy opens again as soon as its files fit together. That can be before the point it had reached.
            long complete = position < last ? UNKNOWN : SAME_AS_BEFORE;
            last = position;
            while (!marks.isEmpty() && marks.getFirst().position() <= position) {
                complete = marks.removeFirst().atMs();
            }
            return complete;
        }
    }

    private final JdbcClient main;
    private final StringRedisTemplate redis;
    private final Settings settings;
    private final Semaphore onMain;
    private final HikariDataSource pool;
    private final JdbcClient replica;
    private final MeterRegistry meters;
    /** Only touched by the one thread of {@link #look}. */
    private final Progress progress = new Progress();
    /** The copy has everything that was saved before this moment. 0: unknown. */
    private volatile long completeUntilMs;
    private boolean wasUsable = true;

    public ReadReplica(JdbcClient main, StringRedisTemplate redis, Settings settings, MeterRegistry meters,
                       @Value("${spring.datasource.username}") String user, @Value("${spring.datasource.password}") String password,
                       @Value("${spring.datasource.hikari.data-source-properties.sslrootcert}") String authority) {
        this.main = main;
        this.redis = redis;
        this.settings = settings;
        this.meters = meters;
        this.onMain = new Semaphore(settings.mainParallel());
        this.pool = settings.url().isBlank() ? null : pool(settings, user, password, authority);
        this.replica = pool == null ? null : JdbcClient.create(pool);
        if (pool != null) {   // without a copy nothing can be behind
            Gauge.builder("replica.lag.seconds", this, ReadReplica::lagSeconds).baseUnit("seconds")
                    .description("How far the copy of the database is behind; NaN: unknown").register(meters);
            Gauge.builder("replica.usable", this, r -> r.isUsable() ? 1 : 0)
                    .description("1: the copy of the database answers and is not far behind").register(meters);
        }
        for (String result : new String[]{"replica", "own_change", "behind", "failed", "refused"}) {   // all from the start: a graph shows 0, not a gap
            count(result);
        }
    }

    private static HikariDataSource pool(Settings settings, String user, String password, String authority) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("replica-hikari");
        config.setJdbcUrl(settings.url());
        config.setUsername(user);
        config.setPassword(password);
        config.setReadOnly(true);
        config.setMaximumPoolSize(settings.poolSize());
        config.setInitializationFailTimeout(-1);   // the app starts without it
        // Together below Envoy's 2.5 s, with time left for the main database.
        config.setConnectionTimeout(500);
        config.setValidationTimeout(250);
        config.addDataSourceProperty("sslmode", "verify-full");   // as for the main database
        config.addDataSourceProperty("sslrootcert", authority);
        config.addDataSourceProperty("socketTimeout", "2");
        config.addDataSourceProperty("connectTimeout", "1");
        config.addDataSourceProperty("tcpKeepAlive", "true");
        config.addDataSourceProperty("logServerErrorDetail", "false");
        config.addDataSourceProperty("ApplicationName", "core-platform-history");
        return new HikariDataSource(config);
    }

    /**
     * Something about these users was saved, a moment ago. Never fails: what is saved is saved, and
     * without the note they see it a second later.
     */
    public void changed(UUID... users) {
        if (replica == null) {
            return;
        }
        try {
            for (UUID user : users) {
                if (user != null) {
                    redis.opsForValue().set(CHANGED + user + "}", Long.toString(System.currentTimeMillis()), settings.maxLag().multipliedBy(4));
                }
            }
        } catch (DataAccessException e) {
            log.atDebug().log("change_not_noted");
        }
    }

    /**
     * @param user  whose data it is
     * @param query only reads, and may run twice
     */
    public <T> T read(UUID user, Function<JdbcClient, T> query) {
        String why = whyNotReplica(user);
        if (why == null) {
            try {
                T result = query.apply(replica);
                count("replica").increment();
                return result;
            } catch (DataAccessException e) {
                if (!isGone(e)) {   // the query itself is wrong, and would be on the main database too: the copy stays in use for the others
                    throw e;
                }
                completeUntilMs = 0;
                why = "failed";
            }
        }
        if (why.equals("none")) {
            return query.apply(main);
        }
        return onMain(query, why);
    }

    /** Gone since the last look, or the query stood in the way of the copying ("conflict with recovery"). */
    private static boolean isGone(DataAccessException e) {
        String state = e.getMostSpecificCause() instanceof SQLException sql ? sql.getSQLState() : null;
        return Outages.isOutage(e) || state != null && (state.startsWith("40") || state.startsWith("57") || state.startsWith("08") || state.startsWith("53"));
    }

    private <T> T onMain(Function<JdbcClient, T> query, String why) {
        try {
            if (!onMain.tryAcquire(300, TimeUnit.MILLISECONDS)) {
                count("refused").increment();
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "HISTORY_BUSY", "Too many at the moment; try again shortly");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        try {
            count(why).increment();
            return query.apply(main);
        } finally {
            onMain.release();
        }
    }

    /** @return null if the copy may answer */
    private String whyNotReplica(UUID user) {
        if (replica == null) {
            return "none";
        }
        long complete = completeUntilMs;
        if (!isUsable()) {
            return "behind";
        }
        try {
            String changed = redis.opsForValue().get(CHANGED + user + "}");
            // One second, because the clocks of two pods are not exactly the same.
            return changed != null && Long.parseLong(changed) + 1_000 > complete ? "own_change" : null;
        } catch (DataAccessException e) {
            return "own_change";   // nobody knows, so better be right than fast
        }
    }

    /**
     * Asks the main database how far its log is, then the copy how far it has read. Everything saved before
     * the first question is in the copy as soon as it has read that far. The usual "time of the last change
     * in the copy" cannot tell a broken copy from a quiet night.
     */
    @Scheduled(fixedDelay = 1_000)
    void look() {
        if (replica == null) {
            return;
        }
        boolean usable = false;
        try {
            long now = System.currentTimeMillis();
            progress.mainHasWritten(now, main.sql("SELECT pg_wal_lsn_diff(pg_current_wal_flush_lsn(), '0/0')").query(Long.class).single());
            // NULL when it is no copy at all but a main database: then it has nothing to say here.
            Long read = replica.sql("SELECT pg_wal_lsn_diff(pg_last_wal_replay_lsn(), '0/0')").query(Long.class).optional().orElse(null);
            long complete = read == null ? Progress.SAME_AS_BEFORE : progress.copyHasRead(read);
            if (complete != Progress.SAME_AS_BEFORE) {
                completeUntilMs = complete;
            }
            usable = isUsable();
        } catch (DataAccessException e) {
            if (!Outages.isOutage(e)) {
                log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("replica_look_failed");
            }
            completeUntilMs = 0;
        }
        if (usable != wasUsable) {   // once per change, not every second
            wasUsable = usable;
            (usable ? log.atInfo() : log.atWarn()).log(usable ? "replica_in_use" : "replica_not_usable_main_database_answers");
        }
    }

    private boolean isUsable() {
        return System.currentTimeMillis() - completeUntilMs <= settings.maxLag().toMillis();
    }

    private double lagSeconds() {
        long complete = completeUntilMs;
        return complete == 0 ? Double.NaN : (System.currentTimeMillis() - complete) / 1000.0;
    }

    private Counter count(String result) {
        return Counter.builder("replica.reads").description("Reads of the past by who answered them, and why not the copy")
                .tag("result", result).register(meters);
    }

    @PreDestroy
    void close() {
        if (pool != null) {
            pool.close();
        }
    }
}
