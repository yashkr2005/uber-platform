package com.uber.payment;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.uber.common.db.ReadReplica;
import com.uber.common.web.ApiException;
import com.uber.trip.Trip;
import com.uber.trip.Trips;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/** What a trip cost, and what a driver has earned. Read from the copy of the database, see {@link ReadReplica}. */
@Service
public class Receipts {

    static final int MAX_DAYS = 62;
    /** There was nothing before it. */
    static final LocalDate FIRST_DAY = LocalDate.of(2020, 1, 1);

    private final Trips trips;
    private final ReadReplica replica;
    private final ZoneId zone;

    Receipts(Trips trips, ReadReplica replica, PaymentProperties properties) {
        this.trips = trips;
        this.replica = replica;
        this.zone = properties.timeZone();
    }

    /**
     * Everybody sees their own side: how the rider pays is not the driver's business, and what the
     * driver keeps is not the rider's.
     *
     * @param tax         inside the amount
     * @param status      for the rider: PENDING, PAID, FAILED (then failure says why, and they can pay again) or WAIVED
     * @param refunded    for the rider: how much support has given back
     * @param platformFee for the driver
     * @param earned      for the driver: what is left for them
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Receipt(UUID tripId, String kind, long amount, long tax, String currency, Instant createdAt,
                          String status, String failure, Long refunded, Instant paidAt, Long platformFee, Long earned) {
    }

    /** @throws ApiException 404, also for a trip of somebody else, and a moment after the ride: the payment comes with the event */
    public Receipt of(UUID tripId, UUID userId) {
        Trip trip = trips.get(tripId, userId);
        Payment p = replica.read(userId, db -> db.sql("SELECT " + Payment.COLUMNS + " FROM payments WHERE trip_id = :trip")
                .param("trip", trip.tripId()).query(Payment.class).optional()).orElseThrow(Payments::notFound);
        return userId.equals(p.riderId())
                ? new Receipt(tripId, p.kind().name(), p.amount(), p.tax(), p.currency(), p.createdAt(), p.status().name(), p.failureCode(),
                        p.refunded(), p.paidAt(), null, null)
                : new Receipt(tripId, p.kind().name(), p.amount(), p.tax(), p.currency(), p.createdAt(), null, null, null, null,
                        p.platformFee(), p.driverShare());
    }

    /** @param trips paid rides and cancellation fees; earned: after refunds the driver had to bear */
    public record Day(LocalDate day, String currency, long trips, long earned) {
    }

    /**
     * What the books say, not the sum of all trips: a refund the driver had to bear counts on the day
     * it was decided. Days without any movement are left out.
     */
    public List<Day> earnings(UUID driverId, LocalDate from, LocalDate to) {
        LocalDate today = LocalDate.now(zone);
        if (from.isBefore(FIRST_DAY) || to.isAfter(today.plusYears(1))) {   // a year with nine digits is a date for Java and none for Postgres
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PERIOD", "Not before " + FIRST_DAY + ", and at most a year from now");
        }
        if (to.isBefore(from) || ChronoUnit.DAYS.between(from, to) >= MAX_DAYS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PERIOD", "At most " + MAX_DAYS + " days, and from not after to");
        }
        // Every column is in the index idx_ledger_entries_account_history: the table itself is not read.
        return replica.read(driverId, db -> db.sql("""
                        SELECT (created_at AT TIME ZONE :zone)::date AS day, currency,
                               count(*) FILTER (WHERE direction = 'CREDIT') AS trips,
                               sum(CASE WHEN direction = 'CREDIT' THEN amount_minor_units ELSE -amount_minor_units END)::bigint AS earned
                        FROM ledger_entries
                        WHERE account_type = 'DRIVER' AND account_owner_id = :driver
                          AND created_at >= (:from::date)::timestamp AT TIME ZONE :zone AND created_at < (:to::date + 1)::timestamp AT TIME ZONE :zone
                        GROUP BY 1, 2 ORDER BY 1 DESC, 2""")
                .param("zone", zone.getId()).param("driver", driverId).param("from", from).param("to", to).query(Day.class).list());
    }
}
