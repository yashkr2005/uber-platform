package com.uber.safety;

import com.uber.auth.message.Message;
import com.uber.auth.message.MessageQueue;
import com.uber.common.id.UuidV7;
import com.uber.common.outbox.Outbox;
import com.uber.common.tracing.Tracing;
import com.uber.common.web.ApiException;
import com.uber.gateway.GatewayClient;
import com.uber.grpc.dispatch.v1.PushTripEventRequest;
import com.uber.grpc.dispatch.v1.RideCheckAlert;
import com.uber.routing.GeoPoint;
import com.uber.trip.Party;
import com.uber.trip.RideQuestions;
import com.uber.trip.Trip;
import com.uber.trip.Trips;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * A ride somebody has to look at, from the first doubt to the decision of a person.
 *
 * <p>First the rider is asked: "Is everything all right?" Most doubts end there. Whoever
 * does not answer, or asks for help, gets a person of ours. Only the rider can say that all
 * is well: it may be the driver who is the danger. For the same reason, a question stays
 * open when the driver ends the trip.
 *
 * <p>The table decides, not the memory of a pod: a doubt that several pods have, or one pod
 * twice, is one case.
 */
@Service
public class SafetyCases implements RideQuestions {

    private static final Logger log = LoggerFactory.getLogger(SafetyCases.class);
    static final String TOPIC = "safety.alerts";
    /** In between, one mail is enough: whoever comes because of the first sees the others. */
    private static final Duration MAIL_PAUSE = Duration.ofMinutes(1);

    /** Who is in the car. */
    record Ride(UUID tripId, UUID riderId, UUID driverId) {
        static Ride of(Trip trip) {
            return new Ride(trip.tripId(), trip.riderId(), trip.driverId());
        }
    }

    enum Outcome { RIDER_OK, FALSE_ALARM, HELPED, CONFIRMED }

    /** @param details what the program has noticed */
    public record Case(UUID caseId, CaseKind kind, boolean urgent, UUID tripId, UUID riderId, UUID driverId, String status,
                       Double lat, Double lng, JsonNode details, Instant createdAt, Instant closedAt, UUID closedBy, String outcome) {
    }

    private record Row(UUID caseId, String kind, boolean urgent, UUID tripId, UUID riderId, UUID driverId, String status,
                       Double lat, Double lng, String details, Instant createdAt, Instant closedAt, UUID closedBy, String outcome) {
    }

    private static final String COLUMNS = "case_id, kind, urgent, trip_id, rider_id, driver_id, status, lat, lng, details::text AS details,"
            + " created_at, closed_at, closed_by, outcome";

    private record Waiting(long urgent, long other, double oldestUrgentSeconds) {
    }

    private final JdbcClient jdbc;
    private final Trips trips;
    private final Outbox outbox;
    private final GatewayClient gateway;
    private final MessageQueue messages;
    private final SafetyProperties properties;
    private final JsonMapper json;
    private final Tracing tracing;
    private final MeterRegistry meters;
    private final TransactionTemplate transaction;
    final AtomicLong mailedAt = new AtomicLong();
    private volatile Waiting waiting = new Waiting(0, 0, 0);

    SafetyCases(JdbcClient jdbc, Trips trips, Outbox outbox, GatewayClient gateway, MessageQueue messages, SafetyProperties properties,
                JsonMapper json, Tracing tracing, MeterRegistry meters, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.trips = trips;
        this.outbox = outbox;
        this.gateway = gateway;
        this.messages = messages;
        this.properties = properties;
        this.json = json;
        this.tracing = tracing;
        this.meters = meters;
        this.transaction = new TransactionTemplate(transactions);
        for (CaseKind kind : CaseKind.values()) {   // all from the start: a graph shows 0, not a gap
            opened(kind);
        }
        for (Outcome outcome : Outcome.values()) {
            closed(outcome);
        }
        Gauge.builder("safety.cases.waiting", () -> waiting.urgent()).tag("urgent", "yes").description("Cases a person has to look at").register(meters);
        Gauge.builder("safety.cases.waiting", () -> waiting.other()).tag("urgent", "no").description("Cases a person has to look at").register(meters);
        Gauge.builder("safety.cases.oldest.urgent", () -> waiting.oldestUrgentSeconds()).baseUnit("seconds")
                .description("How long the oldest urgent case has been waiting for a person").register(meters);
    }

    // --- Opening -------------------------------------------------------------------------------------

    /**
     * @param at where it was; null if nobody knows
     * @return false if this trip has such a case already, or had one a moment ago. A call for help is never "a moment ago":
     *         a program may repeat itself, but whoever calls again needs somebody again
     */
    boolean open(CaseKind kind, Ride ride, GeoPoint at, Map<String, ?> details) {
        String trace = jdbc.sql("SELECT trace_parent FROM active_trips WHERE trip_id = :id").param("id", ride.tripId())
                .query(String.class).optional().orElse(null);
        return tracing.step("safety " + kind.name().toLowerCase(Locale.ROOT), trace, ride.tripId(), () -> save(kind, ride, at, details));
    }

    private boolean save(CaseKind kind, Ride ride, GeoPoint at, Map<String, ?> details) {
        UUID id = UuidV7.next();
        boolean ask = kind.question != null;
        Duration answerWithin = kind == CaseKind.POSSIBLE_CRASH ? properties.answerWithinCrash() : properties.answerWithin();
        boolean isNew = Boolean.TRUE.equals(transaction.execute(status -> {
            int added = jdbc.sql("""
                            INSERT INTO safety_cases (case_id, kind, urgent, trip_id, rider_id, driver_id, status, answer_by, lat, lng, details)
                            SELECT :id, :kind, :urgent, :trip, :rider, :driver, :status,
                                   CASE WHEN :ask THEN now() + :answerWithin * interval '1 millisecond' END, :lat, :lng, CAST(:details AS jsonb)
                            WHERE :again OR NOT EXISTS (SELECT 1 FROM safety_cases WHERE trip_id = :trip AND kind = :kind
                                                        AND closed_at > now() - :pause * interval '1 millisecond')
                            ON CONFLICT (trip_id, kind) WHERE status <> 'CLOSED' DO NOTHING""")
                    .param("id", id).param("kind", kind.name()).param("urgent", kind.urgent)
                    .param("trip", ride.tripId()).param("rider", ride.riderId()).param("driver", ride.driverId())
                    .param("status", ask ? "ASKED" : "WAITING").param("ask", ask).param("answerWithin", answerWithin.toMillis())
                    .param("lat", at == null ? null : at.lat(), java.sql.Types.DOUBLE).param("lng", at == null ? null : at.lng(), java.sql.Types.DOUBLE)
                    .param("details", json.writeValueAsString(details))
                    .param("again", kind == CaseKind.HELP).param("pause", properties.pause().toMillis()).update();
            if (added == 1) {
                event(id, ride.tripId(), kind, ask ? "ASKED" : "WAITING");
            }
            return added == 1;
        }));
        if (!isNew) {
            return false;
        }
        opened(kind).increment();
        log.atWarn().addKeyValue("case_id", id).addKeyValue("trip_id", ride.tripId()).addKeyValue("kind", kind).log("safety_case_opened");
        if (ask) {
            Tracing.start("ride-check", () -> gateway.event(PushTripEventRequest.newBuilder()
                    .setEventId(id.toString()).setTripId(ride.tripId().toString()).setTargetUserId(ride.riderId().toString())
                    .setRideCheckAlert(RideCheckAlert.newBuilder().setReason(kind.question)).build()));   // not reached: the app finds it in /me/trip
        } else if (kind.urgent) {
            callSomebody();
        }
        return true;
    }

    /** Without the place: Kafka keeps it for a month. Whoever needs it asks for the case. */
    private void event(UUID caseId, UUID tripId, CaseKind kind, String status) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("case_id", caseId);
        payload.put("trip_id", tripId);
        payload.put("kind", kind);
        payload.put("urgent", kind.urgent);
        payload.put("status", status);
        payload.put("at_ms", System.currentTimeMillis());
        outbox.add(TOPIC, "SAFETY_CASE", caseId, switch (status) {
            case "ASKED" -> "RiderAsked";
            case "WAITING" -> "HelpNeeded";
            default -> "CaseClosed";
        }, payload);
    }

    // --- What the people in the car say ------------------------------------------------------------------

    @Override
    public Optional<String> openFor(UUID tripId) {
        return jdbc.sql("SELECT kind FROM safety_cases WHERE trip_id = :trip AND status = 'ASKED' ORDER BY case_id DESC LIMIT 1")
                .param("trip", tripId).query(String.class).optional().map(SafetyCases::reason);
    }

    /** A driver can end the trip in the second in which we ask. An app that starts then has no trip any more, and would never show it. */
    @Override
    public Optional<Open> openFor(UUID riderId, UUID exceptAbout) {
        record Asked(UUID tripId, String kind) {
        }
        return jdbc.sql("SELECT trip_id, kind FROM safety_cases WHERE rider_id = :rider AND status = 'ASKED' AND trip_id IS DISTINCT FROM CAST(:except AS uuid)"
                        + " ORDER BY case_id DESC LIMIT 1")
                .param("rider", riderId).param("except", exceptAbout).query(Asked.class).optional()
                .map(asked -> new Open(asked.tripId(), reason(asked.kind())));
    }

    private static String reason(String kind) {
        return CaseKind.valueOf(kind).question.name().substring("RIDE_CHECK_REASON_".length());
    }

    /**
     * "All is well". Closes every open question about this trip, also those that wait for a person already.
     * Not a call for help: whoever holds the phone now may not be the one who has called.
     *
     * @throws ApiException 404 for a trip of others, 403 ONLY_THE_RIDER for the driver
     */
    void allIsWell(UUID tripId, UUID userId) {
        if (trips.get(tripId, userId).partyOf(userId) != Party.RIDER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ONLY_THE_RIDER", "Only the rider can say that all is well");
        }
        List<Row> done = transaction.execute(status -> {
            List<Row> rows = jdbc.sql("UPDATE safety_cases SET status = 'CLOSED', closed_at = now(), outcome = 'RIDER_OK'"
                            + " WHERE trip_id = :trip AND status <> 'CLOSED' AND urgent AND kind <> 'HELP' RETURNING " + COLUMNS)
                    .param("trip", tripId).query(Row.class).list();
            rows.forEach(row -> event(row.caseId(), tripId, CaseKind.valueOf(row.kind()), "CLOSED"));
            return rows;
        });
        closed(Outcome.RIDER_OK).increment(done.size());
    }

    /**
     * A call for help, from either side, at any time from the moment a driver was found until an hour after the end.
     * A second tap is the same call. The other side's call is not: the one who answers has to know of both.
     *
     * @param at where the phone is; null if it does not say
     */
    void help(UUID tripId, UUID userId, GeoPoint at) {
        Trip trip = trips.get(tripId, userId);
        Instant ended = trip.completedAt() != null ? trip.completedAt() : trip.cancelledAt();
        if (trip.driverId() == null || ended != null && ended.isBefore(Instant.now().minus(Duration.ofHours(1)))) {
            throw new ApiException(HttpStatus.CONFLICT, "NO_RIDE", "There is no ride to help with; in an emergency call 112");
        }
        Party by = trip.partyOf(userId);
        // Whoever closes the case between the two steps makes both of them do nothing. Then this is a new call.
        for (int tries = 0; tries < 3; tries++) {
            if (open(CaseKind.HELP, Ride.of(trip), at, Map.of("by", by, "trip_status", trip.status())) || calledAgain(tripId, by, trip, at)) {
                return;
            }
        }
        throw new IllegalStateException("a call for help was not saved");
    }

    /** @return false if there is no open call for help any more */
    private boolean calledAgain(UUID tripId, Party by, Trip trip, GeoPoint at) {
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("at_ms", System.currentTimeMillis());
        call.put("trip_status", trip.status());
        if (at != null) {
            call.put("lat", at.lat());
            call.put("lng", at.lng());
        }
        // One entry for each side, the latest: a finger that does not stop tapping writes no long list.
        Optional<Boolean> known = jdbc.sql("""
                        UPDATE safety_cases AS c
                        SET lat = coalesce(c.lat, :lat), lng = coalesce(c.lng, :lng), details = c.details || jsonb_build_object('calls',
                                coalesce(c.details -> 'calls', '{}'::jsonb) || jsonb_build_object(CAST(:by AS text), CAST(:call AS jsonb)))
                        FROM (SELECT case_id, coalesce(details ->> 'by' = :by, false) OR details -> 'calls' -> CAST(:by AS text) IS NOT NULL AS known
                              FROM safety_cases WHERE trip_id = :trip AND kind = 'HELP' AND status <> 'CLOSED' FOR UPDATE) before
                        WHERE c.case_id = before.case_id RETURNING before.known""")
                .param("lat", at == null ? null : at.lat(), java.sql.Types.DOUBLE).param("lng", at == null ? null : at.lng(), java.sql.Types.DOUBLE)
                .param("by", by.name()).param("call", json.writeValueAsString(call)).param("trip", tripId)
                .query(Boolean.class).optional();
        if (known.isPresent() && !known.get()) {
            log.atWarn().addKeyValue("trip_id", tripId).addKeyValue("by", by).log("safety_case_called_by_the_other_side_too");
            callSomebody();
        }
        return known.isPresent();
    }

    // --- What our people do ----------------------------------------------------------------------------------

    /** Whoever was asked and has not answered: now it is up to a person. */
    @Scheduled(fixedDelay = 2_000)
    void noAnswer() {
        try {
            List<Row> late = transaction.execute(status -> {
                List<Row> rows = jdbc.sql("UPDATE safety_cases SET status = 'WAITING' WHERE case_id IN ("
                                + "SELECT case_id FROM safety_cases WHERE status = 'ASKED' AND answer_by <= now() ORDER BY answer_by LIMIT 100"
                                + " FOR UPDATE SKIP LOCKED) RETURNING " + COLUMNS)
                        .query(Row.class).list();
                rows.forEach(row -> event(row.caseId(), row.tripId(), CaseKind.valueOf(row.kind()), "WAITING"));
                return rows;
            });
            if (!late.isEmpty()) {
                late.forEach(row -> log.atWarn().addKeyValue("case_id", row.caseId()).addKeyValue("trip_id", row.tripId())
                        .addKeyValue("kind", row.kind()).log("rider_did_not_answer"));
                callSomebody();
            }
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("safety_cases_not_read");
        }
    }

    /** A mail at once; the alert in Prometheus comes after it if nobody looks. No details: mail is not a safe place for them. */
    private void callSomebody() {
        long now = System.currentTimeMillis();
        long before = mailedAt.get();
        if (!properties.opsMail().isBlank() && now - before >= MAIL_PAUSE.toMillis() && mailedAt.compareAndSet(before, now)) {
            Thread.ofVirtual().name("ops-mail").start(() -> messages.notice(Message.notice(Message.Kind.RIDE_NEEDS_HELP, null, properties.opsMail())));
        }
    }

    /** @param after the last case of the page before, or null */
    List<Case> waiting(UUID after, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM safety_cases WHERE status = 'WAITING'"
                        + " AND (CAST(:after AS uuid) IS NULL OR (NOT urgent, case_id) > (SELECT NOT urgent, case_id FROM safety_cases WHERE case_id = :after))"
                        + " ORDER BY urgent DESC, case_id LIMIT :limit")
                .param("after", after).param("limit", limit).query(Row.class).list().stream().map(this::of).toList();
    }

    Case find(UUID caseId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM safety_cases WHERE case_id = :id").param("id", caseId)
                .query(Row.class).optional().map(this::of).orElseThrow(SafetyCases::notFound);
    }

    /**
     * @param alsoSave runs in the same transaction, if this call closes the case
     * @throws ApiException 409 if somebody else was faster
     */
    Case close(UUID caseId, UUID adminId, Outcome outcome, Consumer<Case> alsoSave) {
        Case result = transaction.execute(status -> {
            Case c = jdbc.sql("UPDATE safety_cases SET status = 'CLOSED', closed_at = now(), closed_by = :admin, outcome = :outcome"
                            + " WHERE case_id = :id AND status <> 'CLOSED' RETURNING " + COLUMNS)
                    .param("admin", adminId).param("outcome", outcome.name()).param("id", caseId).query(Row.class).optional().map(this::of)
                    .orElseThrow(() -> find(caseId) == null ? notFound()
                            : new ApiException(HttpStatus.CONFLICT, "CASE_CLOSED", "Somebody has closed this case already"));
            event(caseId, c.tripId(), c.kind(), "CLOSED");
            alsoSave.accept(c);
            return c;
        });
        closed(outcome).increment();
        return result;
    }

    @Scheduled(fixedDelay = 5_000, initialDelay = 5_000)
    void measure() {
        try {
            waiting = jdbc.sql("""
                            SELECT count(*) FILTER (WHERE urgent) AS urgent, count(*) FILTER (WHERE NOT urgent) AS other,
                                   coalesce(extract(epoch FROM now() - min(coalesce(answer_by, created_at)) FILTER (WHERE urgent)), 0)::float8
                                       AS oldest_urgent_seconds
                            FROM safety_cases WHERE status = 'WAITING'""").query(Waiting.class).single();
        } catch (DataAccessException | TransactionException e) {
            // the last numbers stay; the database has its own alerts
        }
    }

    /** Where somebody was is nobody's business any more when the case is long closed. */
    @Scheduled(initialDelay = 25, fixedDelay = 24 * 60, timeUnit = TimeUnit.MINUTES)
    int forgetPlaces() {
        try {
            return jdbc.sql("UPDATE safety_cases SET lat = NULL, lng = NULL, details = details - 'calls'"
                    + " WHERE (lat IS NOT NULL OR details -> 'calls' IS NOT NULL) AND status = 'CLOSED'"
                    + " AND closed_at < now() - interval '90 days'").update();
        } catch (DataAccessException | TransactionException e) {
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("safety_places_not_forgotten");
            return 0;
        }
    }

    // --- What they share ---------------------------------------------------------------------------------------

    private Case of(Row r) {
        return new Case(r.caseId(), CaseKind.valueOf(r.kind()), r.urgent(), r.tripId(), r.riderId(), r.driverId(), r.status(), r.lat(), r.lng(),
                json.readTree(r.details()), r.createdAt(), r.closedAt(), r.closedBy(), r.outcome());
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "CASE_NOT_FOUND", "No such case");
    }

    private Counter opened(CaseKind kind) {
        return Counter.builder("safety.cases.opened").description("Rides somebody had to be asked about")
                .tag("kind", kind.name().toLowerCase(Locale.ROOT)).register(meters);
    }

    private Counter closed(Outcome outcome) {
        return Counter.builder("safety.cases.closed").description("How cases ended")
                .tag("outcome", outcome.name().toLowerCase(Locale.ROOT)).register(meters);
    }
}
