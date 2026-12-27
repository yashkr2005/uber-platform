package com.uber.common.background;

import com.uber.common.db.Sql;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

/**
 * Makes sure that only one pod does a job at a time (table leases). Whoever holds
 * the lease extends it with every round. If the pod dies, another one takes over
 * when the lease has run out.
 *
 * <p>A pod that hangs for longer than its lease may wake up and go on although
 * another one has taken over. So a lease keeps two pods from doing the same work,
 * but a job must stay correct when that happens once.
 */
@Component
public class Leases {

    private final JdbcClient jdbc;
    private final String owner = UUID.randomUUID().toString();   // new with every start of the app

    public Leases(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Takes or extends the lease. The clock is the database's, the same for all pods. A lease that is lost with a crash
     * of the database is taken again, perhaps by another pod: that is the "once" above.
     */
    public boolean hold(String name, Duration duration) {
        return hold(name, owner, duration);
    }

    boolean hold(String name, String owner, Duration duration) {
        return jdbc.sql("""
                        INSERT INTO leases AS l (name, owner, expires_at)
                        SELECT :name, :owner, now() + :ms * interval '1 millisecond' WHERE\s""" + Sql.WITHOUT_WAITING_FOR_THE_DISK + """
                        ON CONFLICT (name) DO UPDATE SET owner = excluded.owner, expires_at = excluded.expires_at
                        WHERE l.owner = excluded.owner OR l.expires_at < now()""")
                .param("name", name).param("owner", owner).param("ms", duration.toMillis())
                .update() == 1;
    }

    /** Lets another pod take over at once, not only when the lease has run out. */
    public void release(String name) {
        jdbc.sql("DELETE FROM leases WHERE name = :name AND owner = :owner AND " + Sql.WITHOUT_WAITING_FOR_THE_DISK)
                .param("name", name).param("owner", owner).update();
    }
}
