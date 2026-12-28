package com.uber.trip;

import com.uber.common.db.ReadReplica;
import com.uber.common.db.Sql;
import com.uber.common.id.UuidV7;
import com.uber.common.outbox.Outbox;
import com.uber.common.tracing.Tracing;
import com.uber.common.web.ApiException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The life of a trip after the booking. Every change of its state happens here, and
 * each is one transaction over everything that belongs together: the trip, the row
 * in active_trips, the driver's status and the event for Kafka.
 *
 * <p><b>Two people at the same moment.</b> Each change first locks the trip's row in
 * active_trips. "The rider cancels" and "the driver accepts" come one after the
 * other, and the second one sees what the first has done. The version in the UPDATE
 * stands behind that: a change that skipped the lock would change nothing.
 *
 * <p><b>Repeated taps.</b> A phone that got no answer sends the request again. If the
 * trip already is where the request wants it, the answer is the trip, not an error.
 *
 * <p><b>Other people's trips</b> do not exist: 404, the same as for an ID that was
 * never given out.
 *
 * <p>Each transaction locks one row of active_trips first and touches drivers and
 * trips only after that, so two of them never wait for each other in a circle.
 */
@Service
public class Trips {

    private static final Logger log = LoggerFactory.getLogger(Trips.class);
    public static final String TOPIC = "trip.events";

    private final JdbcClient jdbc;
    private final RidePins pins;
    private final Outbox outbox;
    private final CancellationFees fees;
    private final ReadReplica replica;
    private final Tracing tracing;
    private final ApplicationEventPublisher events;
    private final MeterRegistry meters;
    private final TransactionTemplate transaction;
    private final Timer timeToDriver;
    private final LastPositions positions;

    public Trips(JdbcClient jdbc, RidePins pins, Outbox outbox, CancellationFees fees, LastPositions positions, ReadReplica replica, Tracing tracing,
                 ApplicationEventPublisher events, MeterRegistry meters, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.pins = pins;
        this.outbox = outbox;
        this.fees = fees;
        this.positions = positions;
        this.replica = replica;
        this.tracing = tracing;
        this.events = events;
        this.meters = meters;
        this.transaction = new TransactionTemplate(transactions);
        this.timeToDriver = Timer.builder("trips.time.to.driver").description("From the booking until a driver has accepted")
                .serviceLevelObjectives(Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofSeconds(30),
                        Duration.ofSeconds(60), Duration.ofSeconds(120), Duration.ofSeconds(180))
                .register(meters);
        for (TripStatus status : TripStatus.values()) {   // all from the start: a graph shows 0, not a gap
            if (status != TripStatus.CANCELLED) {
                changes(status, "none");
            }
        }
        for (CancelReason reason : CancelReason.values()) {
            changes(TripStatus.CANCELLED, reason.name());
        }
        for (String result : new String[]{"ok", "wrong", "locked"}) {
            pinEntries(result);
        }
    }

    // --- Reading ---------------------------------------------------------------------

    /** Found in one monthly partition: the time a trip was created is part of its ID. */
    public Optional<Trip> find(UUID tripId) {
        if (tripId.version() != 7) {
            return Optional.empty();
        }
        return jdbc.sql("SELECT " + Trip.COLUMNS + " FROM trips WHERE trip_id = :id AND created_at = :created")
                .param("id", tripId).param("created", Sql.time(UuidV7.timestamp(tripId))).query(Trip.class).optional();
    }

    /** @throws ApiException 404 also for a trip of somebody else */
    public Trip get(UUID tripId, UUID userId) {
        return find(tripId).filter(t -> t.partyOf(userId) != null).orElseThrow(Trips::notFound);
    }

    /** The trip this rider or driver is on right now. */
    public Optional<Trip> current(UUID userId) {
        return jdbc.sql("SELECT trip_id FROM active_trips WHERE rider_id = :id OR driver_id = :id")
                .param("id", userId).query(UUID.class).optional().flatMap(this::find);
    }

    // --- The steps of a trip -----------------------------------------------------------

    /**
     * A driver takes the trip they were offered. This transaction, not the lock in
     * Redis, decides who gets it.
     *
     * @throws ApiException 409 OFFER_GONE: expired, cancelled, or never made to this driver
     */
    public Trip accept(UUID offerId, UUID driverId) {
        return change(() -> {
            Active active = lock("offer_id = :id", offerId).orElseThrow(Trips::offerGone);
            if (driverId.equals(active.driverId())) {
                return new Done(find(active.tripId()).orElseThrow(), null, null);   // the second tap
            }
            if (!driverId.equals(active.offerDriverId()) || !active.offerOpen()) {
                throw offerGone();
            }
            int free = jdbc.sql("""
                            UPDATE drivers SET current_status = 'ON_TRIP', version = version + 1
                            WHERE driver_id = :driver AND current_status = 'AVAILABLE' AND kyc_status = 'APPROVED'""")
                    .param("driver", driverId).update();
            if (free == 0) {
                throw new ApiException(HttpStatus.CONFLICT, "DRIVER_NOT_AVAILABLE", "Go online first, or finish your trip");
            }
            jdbc.sql("""
                            UPDATE active_trips SET driver_id = :driver, offer_driver_id = NULL, offer_expires_at = NULL
                            WHERE trip_id = :trip""")
                    .param("driver", driverId).param("trip", active.tripId()).update();
            Trip before = find(active.tripId()).orElseThrow();
            Trip after = write(before, active, TripStatus.DRIVER_ASSIGNED, Party.DRIVER, "assigned_at = :at, driver_id = :driver",
                    Map.of("driver", driverId), Map.of());
            return new Done(after, active, () -> timeToDriver.record(Duration.between(after.createdAt(), after.assignedAt())));
        });
    }

    /**
     * The driver says that they are at the pickup. Believed for the ride itself, also when the phone's GPS is wrong or its
     * position is not known: a rider who stands beside the car wants to start. But the waiting, which can cost the rider a
     * fee, only counts from the moment on in which the phone was really near. Whoever has tapped too early taps again.
     */
    public Trip arrive(UUID tripId, UUID driverId) {
        boolean near = nearPickup(tripId, driverId);
        return change(() -> {
            Locked trip = lockAs(tripId, driverId);
            boolean again = trip.is(TripStatus.DRIVER_ARRIVED);
            Trip after = again ? trip.trip()
                    : write(trip.trip(), trip.active(), TripStatus.DRIVER_ARRIVED, trip.party(), "arrived_at = :at", Map.of(), Map.of());
            if (near && trip.active().waitingSince() == null) {
                jdbc.sql("UPDATE active_trips SET waiting_since = :at WHERE trip_id = :id")
                        .param("at", Sql.time(again ? Instant.now() : after.arrivedAt())).param("id", tripId).update();
            }
            return again ? trip.unchanged() : trip.done(after);
        });
    }

    /** Asks Redis, so never in a transaction that holds a lock. */
    private boolean nearPickup(UUID tripId, UUID driverId) {
        return find(tripId).filter(trip -> driverId.equals(trip.driverId()))
                .flatMap(trip -> positions.ifKnown(trip.cityId(), driverId).map(at -> fees.isNear(at, trip.pickup()))).orElse(false);
    }

    /**
     * Starts the ride with the PIN the rider has told the driver. Five wrong tries
     * lock it, and the rider has to ask for a new one: 10,000 PINs are quickly tried
     * out, and a driver who starts without the rider gets paid for nothing.
     *
     * @throws ApiException 409 WRONG_PIN or PIN_LOCKED
     */
    public Trip start(UUID tripId, UUID driverId, String pin) {
        // The count of wrong tries must be saved although the request fails, so the error is thrown after the commit.
        ApiException[] refused = new ApiException[1];
        Trip result = change(() -> {
            Locked trip = lockAs(tripId, driverId);
            if (trip.is(TripStatus.IN_PROGRESS)) {
                return trip.unchanged();
            }
            requireStep(trip.trip(), TripStatus.IN_PROGRESS, trip.party());
            int attempts = trip.active().pinAttempts();
            if (attempts >= RidePins.MAX_ATTEMPTS) {
                refused[0] = pinLocked();
                return trip.unchanged();
            }
            if (!pins.matches(pin, tripId, trip.active().pinVersion())) {
                jdbc.sql("UPDATE active_trips SET pin_attempts = pin_attempts + 1 WHERE trip_id = :id").param("id", tripId).update();
                int left = RidePins.MAX_ATTEMPTS - attempts - 1;
                refused[0] = left == 0 ? pinLocked() : new ApiException(HttpStatus.CONFLICT, "WRONG_PIN",
                        "This is not the rider's PIN; tries left: " + left);
                return trip.unchanged();
            }
            Trip after = write(trip.trip(), trip.active(), TripStatus.IN_PROGRESS, trip.party(), "started_at = :at", Map.of(), Map.of());
            return new Done(after, trip.active(), () -> pinEntries("ok").increment());
        });
        if (refused[0] != null) {
            pinEntries(refused[0].code().equals("PIN_LOCKED") ? "locked" : "wrong").increment();
            throw refused[0];
        }
        return result;
    }

    /** A new ride PIN, when the old one is locked or somebody else has seen it. */
    public Trip renewPin(UUID tripId, UUID riderId) {
        return change(() -> {
            Locked trip = lockAs(tripId, riderId);
            if (trip.party() != Party.RIDER || trip.trip().status().ended() || trip.is(TripStatus.IN_PROGRESS)) {
                throw new ApiException(HttpStatus.CONFLICT, "PIN_NOT_NEEDED", "This trip needs no PIN any more");
            }
            jdbc.sql("UPDATE active_trips SET pin_version = pin_version + 1, pin_attempts = 0 WHERE trip_id = :id")
                    .param("id", tripId).update();
            return trip.unchanged();
        });
    }

    /** The ride is over. The rider pays the price agreed at the booking, whatever way the driver took. */
    public Trip complete(UUID tripId, UUID driverId) {
        return change(() -> {
            Locked trip = lockAs(tripId, driverId);
            return trip.is(TripStatus.COMPLETED) ? trip.unchanged() : complete(trip);
        });
    }

    private Done complete(Locked trip) {
        Trip before = trip.trip();
        Trip after = write(before, trip.active(), TripStatus.COMPLETED, trip.party(), "completed_at = :at, final_fare = estimated_fare", Map.of(),
                Map.of("fare", before.estimatedFare(), "currency", before.currency()));
        end(after);
        return trip.done(after);
    }

    /** @throws ApiException 409 once the ride has started: only support can end it then */
    public Trip cancel(UUID tripId, UUID userId, CancelReason reason) {
        // Not the one who has waited for a minute, driven on, and says "nobody there" from the next street.
        boolean stillThere = reason == CancelReason.RIDER_NOT_THERE && nearPickup(tripId, userId);
        return change(() -> {
            Locked trip = lockAs(tripId, userId);
            return trip.is(TripStatus.CANCELLED) ? trip.unchanged() : cancel(trip, trip.party(), reason, stillThere);
        });
    }

    /**
     * Support completes a ride whose driver cannot do it: the phone is broken, and the rider has arrived. Paid like any other.
     *
     * @param alsoSave runs in the same transaction, if this call ends the trip
     * @return the trip, also if it had ended already; empty if there is no such trip
     * @throws ApiException 409 if the ride has not started
     */
    public Optional<Trip> completeBySystem(UUID tripId, Consumer<Trip> alsoSave) {
        return Optional.ofNullable(change(() -> {
            Active active = lock("trip_id = :id", tripId).orElse(null);
            Trip trip = find(tripId).orElse(null);
            if (trip == null || trip.status().ended()) {
                return new Done(trip, null, null);
            }
            Done done = complete(new Locked(trip, active, Party.SYSTEM));
            alsoSave.accept(trip);
            return done;
        }));
    }

    /**
     * Ends a trip for which no driver was found, or one that is stuck (support).
     *
     * @param alsoSave runs in the same transaction, if this call ends the trip
     * @return the trip, also if it had ended already; empty if there is no such trip
     */
    public Optional<Trip> cancelBySystem(UUID tripId, CancelReason reason, Consumer<Trip> alsoSave) {
        return Optional.ofNullable(change(() -> {
            Active active = lock("trip_id = :id", tripId).orElse(null);
            Trip trip = find(tripId).orElse(null);
            if (trip == null || trip.status().ended()) {
                return new Done(trip, null, null);
            }
            // The search has given up, but a driver accepted a moment before we got the lock.
            if (reason == CancelReason.NO_DRIVER_FOUND && trip.status() != TripStatus.REQUESTED) {
                return new Done(trip, null, null);
            }
            Done done = cancel(new Locked(trip, active, Party.SYSTEM), Party.SYSTEM, reason, false);
            alsoSave.accept(trip);
            return done;
        }));
    }

    private Done cancel(Locked trip, Party who, CancelReason reason, boolean stillThere) {
        if (!reason.isFor(who)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "REASON_NOT_ALLOWED", "This reason is not for you to give");
        }
        Map<String, Object> details = new LinkedHashMap<>(Map.of("cancelled_by", who.name(), "reason", reason.name()));
        if (trip.active() != null && trip.active().offerDriverId() != null) {
            details.put("offered_driver_id", trip.active().offerDriverId());   // takes the offer off that phone
        }
        Active active = trip.active();
        long fee = fees.fee(trip.trip(), who, reason, active == null ? null : active.pickupEtaSeconds(),
                active == null || who == Party.DRIVER && !stillThere ? null : active.waitingSince(), Instant.now());
        if (fee > 0) {
            details.put("fare", fee);   // starts the payment, see TripCharges
            details.put("currency", trip.trip().currency());
        }
        Trip after = write(trip.trip(), trip.active(), TripStatus.CANCELLED, who,
                "cancelled_at = :at, cancelled_by = :by, cancellation_reason = :reason, final_fare = :fee",
                Map.of("by", who.name(), "reason", reason.name(), "fee", fee), details);
        end(after);
        return trip.done(after);
    }

    // --- What all steps share --------------------------------------------------------------

    /** What a transaction leaves behind. active: only if something has changed. */
    private record Done(Trip trip, Active active, Runnable then) {
    }

    /** A row of active_trips. offerOpen: by the clock of the database. traceParent: see {@link Tracing}. */
    private record Active(UUID tripId, UUID driverId, UUID offerId, UUID offerDriverId, boolean offerOpen, int pinVersion, int pinAttempts,
                          Integer pickupEtaSeconds, Instant waitingSince, String traceParent) {
    }

    private record Locked(Trip trip, Active active, Party party) {
        boolean is(TripStatus status) {
            return trip.status() == status;
        }

        Done unchanged() {
            return new Done(trip, null, null);
        }

        Done done(Trip after) {
            return new Done(after, active, null);
        }
    }

    private Trip change(Supplier<Done> work) {
        Done done = transaction.execute(status -> work.get());
        if (done.active() == null) {
            return done.trip();
        }
        Trip trip = done.trip();
        changes(trip.status(), trip.cancellationReason() == null ? "none" : trip.cancellationReason().name()).increment();
        log.atInfo().addKeyValue("trip_id", trip.tripId()).addKeyValue("status", trip.status()).addKeyValue("version", trip.version())
                .addKeyValue("reason", trip.cancellationReason()).log("trip_changed");
        if (done.then() != null) {
            done.then().run();
        }
        Tracing.in(done.active().traceParent(), () -> tell(new TripChanged(trip, done.active().offerId(), done.active().offerDriverId())));
        return trip;
    }

    /** The change is saved. Whatever goes wrong now must not tell the phone that it failed. */
    void tell(TripChanged changed) {
        replica.changed(changed.trip().riderId(), changed.trip().driverId());   // so that both see it in their history at once
        try {
            events.publishEvent(changed);
        } catch (RuntimeException e) {
            log.atError().setCause(e).addKeyValue("trip_id", changed.trip().tripId()).log("trip_change_not_followed_up");
        }
    }

    /**
     * Locks the trip until the end of the transaction. The trip itself has to be read
     * afterwards, in a second statement: a join with FOR UPDATE would wait for the
     * lock and then return the trip as it was before the wait.
     */
    private Optional<Active> lock(String condition, UUID id) {
        return jdbc.sql("""
                        SELECT trip_id, driver_id, offer_id, offer_driver_id, coalesce(offer_expires_at > now(), false) AS offer_open,
                               pin_version, pin_attempts, pickup_eta_seconds, waiting_since, trace_parent
                        FROM active_trips WHERE\s""" + condition + " FOR UPDATE")
                .param("id", id).query(Active.class).optional();
    }

    /** For the rider or driver of this trip only. active is null when it has ended. */
    private Locked lockAs(UUID tripId, UUID userId) {
        Active active = lock("trip_id = :id", tripId).orElse(null);
        Trip trip = get(tripId, userId);
        return new Locked(trip, active, trip.partyOf(userId));
    }

    private static void requireStep(Trip trip, TripStatus to, Party who) {
        if (!trip.status().allows(to, who)) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "Not possible while the trip is " + trip.status());
        }
    }

    private Trip write(Trip before, Active active, TripStatus to, Party who, String set, Map<String, Object> params, Map<String, ?> details) {
        requireStep(before, to, who);
        return tracing.step("trip " + to, active == null ? null : active.traceParent(), before.tripId(),
                () -> write(before, to, set, params, details));
    }

    private Trip write(Trip before, TripStatus to, String set, Map<String, Object> params, Map<String, ?> details) {
        // Never earlier than the step before, even if this pod's clock is a little behind the other's.
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant at = now.isBefore(before.changedAt()) ? before.changedAt() : now;
        Trip after = jdbc.sql("UPDATE trips SET status = :to, version = version + 1, " + set
                        + " WHERE trip_id = :id AND created_at = :created AND version = :version RETURNING " + Trip.COLUMNS)
                .param("to", to.name()).param("at", Sql.time(at)).params(params)
                .param("id", before.tripId()).param("created", Sql.time(before.createdAt())).param("version", before.version())
                .query(Trip.class).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "TRIP_CHANGED", "The trip was changed meanwhile; load it again"));
        addEvent(after, at, details);
        return after;
    }

    /** IDs, states and amounts only: whoever needs a name or a place asks for it. */
    void addEvent(Trip trip, Instant at, Map<String, ?> details) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("trip_id", trip.tripId());
        payload.put("version", trip.version());
        payload.put("status", trip.status());
        payload.put("at_ms", at.toEpochMilli());
        payload.put("city_id", trip.cityId());
        payload.put("rider_id", trip.riderId());
        payload.put("driver_id", trip.driverId());
        payload.putAll(details);
        outbox.add(TOPIC, "TRIP", trip.tripId(), eventType(trip.status()), payload);
    }

    private static String eventType(TripStatus status) {
        return switch (status) {
            case REQUESTED -> "TripRequested";
            case DRIVER_ASSIGNED -> "DriverAssigned";
            case DRIVER_ARRIVED -> "DriverArrived";
            case IN_PROGRESS -> "TripStarted";
            case COMPLETED -> "TripCompleted";
            case CANCELLED -> "TripCancelled";
        };
    }

    /** Rider and driver are free again, and the driver's position is nobody's business any more. */
    private void end(Trip trip) {
        jdbc.sql("DELETE FROM active_trips WHERE trip_id = :trip").param("trip", trip.tripId()).update();
        if (trip.driverId() == null) {
            return;
        }
        int freed = jdbc.sql("""
                        UPDATE drivers SET current_status = 'AVAILABLE', version = version + 1, total_trips = total_trips + :done
                        WHERE driver_id = :driver AND current_status = 'ON_TRIP'""")
                .param("driver", trip.driverId()).param("done", trip.status() == TripStatus.COMPLETED ? 1 : 0).update();
        if (freed != 1) {
            log.atError().addKeyValue("trip_id", trip.tripId()).addKeyValue("driver_id", trip.driverId()).log("driver_was_not_on_trip");
        }
        jdbc.sql("INSERT INTO tracking_stops (trip_id, driver_id) VALUES (:trip, :driver)")
                .param("trip", trip.tripId()).param("driver", trip.driverId()).update();
    }

    Counter changes(TripStatus status, String reason) {
        return Counter.builder("trips.changes").description("Trips that reached a state; reason: why they were cancelled")
                .tag("status", status.name().toLowerCase(Locale.ROOT)).tag("reason", reason.toLowerCase(Locale.ROOT)).register(meters);
    }

    private Counter pinEntries(String result) {
        return Counter.builder("trips.pin.entries").description("Ride PINs typed in by drivers").tag("result", result).register(meters);
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "TRIP_NOT_FOUND", "No such trip");
    }

    private static ApiException offerGone() {
        return new ApiException(HttpStatus.CONFLICT, "OFFER_GONE", "This offer is no longer open");
    }

    private static ApiException pinLocked() {
        return new ApiException(HttpStatus.CONFLICT, "PIN_LOCKED", "Too many wrong tries; the rider has to ask for a new PIN");
    }
}
