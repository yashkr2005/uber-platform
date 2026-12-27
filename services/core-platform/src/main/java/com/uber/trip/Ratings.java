package com.uber.trip;

import com.uber.common.db.ReadReplica;
import com.uber.common.web.ApiException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Stars after a ride: the rider for the driver, and the driver for the rider. Once each,
 * within a week, and only by the two people who were in the car.
 *
 * <p>Only stars and no text: people write names and phone numbers into text fields.
 *
 * <p>Everybody starts as if they had ten ratings with five stars. Otherwise a new driver
 * whose very first rider was in a bad mood would stand there with 1.0.
 */
@Service
public class Ratings {

    private static final Duration OPEN_FOR = Duration.ofDays(7);
    private static final int HEAD_START = 10;

    private final JdbcClient jdbc;
    private final Trips trips;
    private final ReadReplica replica;
    private final TransactionTemplate transaction;
    private final Counter[] given = new Counter[5];

    Ratings(JdbcClient jdbc, Trips trips, ReadReplica replica, MeterRegistry meters, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.trips = trips;
        this.replica = replica;
        this.transaction = new TransactionTemplate(transactions);
        for (int stars = 1; stars <= 5; stars++) {
            given[stars - 1] = Counter.builder("ratings.given").description("Ratings after a ride").tag("stars", String.valueOf(stars)).register(meters);
        }
    }

    private record Totals(long stars, long ratings) {
    }

    /** @throws ApiException 404 for a trip of others, 409 RATING_CLOSED or ALREADY_RATED (with other stars; the same ones again are fine) */
    public void rate(UUID tripId, UUID userId, int stars) {
        Trip trip = trips.get(tripId, userId);
        Party by = trip.partyOf(userId);
        if (trip.status() != TripStatus.COMPLETED || trip.completedAt().isBefore(Instant.now().minus(OPEN_FOR))) {
            throw new ApiException(HttpStatus.CONFLICT, "RATING_CLOSED", "Only completed trips can be rated, for a week");
        }
        UUID rated = by == Party.RIDER ? trip.driverId() : trip.riderId();
        boolean isNew = Boolean.TRUE.equals(transaction.execute(status -> save(tripId, by, rated, stars)));
        if (isNew) {
            given[stars - 1].increment();
            replica.changed(trip.riderId(), trip.driverId());
        }
    }

    private boolean save(UUID tripId, Party by, UUID rated, int stars) {
        int added = jdbc.sql("""
                        INSERT INTO trip_ratings (trip_id, rated_by, rated_id, stars) VALUES (:trip, :by, :rated, :stars)
                        ON CONFLICT (trip_id, rated_by) DO NOTHING""")
                .param("trip", tripId).param("by", by.name()).param("rated", rated).param("stars", stars).update();
        if (added == 0) {
            if (jdbc.sql("SELECT stars FROM trip_ratings WHERE trip_id = :trip AND rated_by = :by")
                    .param("trip", tripId).param("by", by.name()).query(Integer.class).single() != stars) {
                throw new ApiException(HttpStatus.CONFLICT, "ALREADY_RATED", "You have rated this trip already");
            }
            return false;
        }
        // Adds in the database: two ratings at the same moment both count.
        Totals totals = jdbc.sql("""
                        INSERT INTO rating_totals AS t (user_id, stars, ratings) VALUES (:rated, :stars, 1)
                        ON CONFLICT (user_id) DO UPDATE SET stars = t.stars + excluded.stars, ratings = t.ratings + 1
                        RETURNING stars, ratings""")
                .param("rated", rated).param("stars", stars).query(Totals.class).single();
        if (by == Party.RIDER) {
            jdbc.sql("UPDATE drivers SET rating_avg = :avg WHERE driver_id = :id").param("avg", average(totals)).param("id", rated).update();
        }
        return true;
    }

    /** What the driver sees about a rider. */
    BigDecimal ofRider(UUID riderId) {
        return average(jdbc.sql("SELECT stars, ratings FROM rating_totals WHERE user_id = :id").param("id", riderId)
                .query(Totals.class).optional().orElse(new Totals(0, 0)));
    }

    static BigDecimal average(long stars, long ratings) {
        return BigDecimal.valueOf(5L * HEAD_START + stars).divide(BigDecimal.valueOf(HEAD_START + ratings), 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal average(Totals totals) {
        return average(totals.stars(), totals.ratings());
    }
}
