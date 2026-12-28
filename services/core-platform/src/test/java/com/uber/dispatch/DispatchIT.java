package com.uber.dispatch;

import com.uber.common.resilience.Rush;
import com.uber.common.web.ApiException;
import com.uber.dispatch.DriverSearch.Candidate;
import com.uber.common.tracing.Tracing;
import com.uber.driver.DriverPresence;
import com.uber.grpc.dispatch.v1.DeliveryStatus;
import com.uber.grpc.dispatch.v1.PushRideOfferRequest;
import com.uber.pricing.VehicleTier;
import com.uber.routing.GeoPoint;
import com.uber.routing.Hexagons;
import com.uber.routing.Routes;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Account;
import com.uber.trip.Trip;
import com.uber.trip.TripStatus;
import com.uber.trip.Trips;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static com.uber.support.Road.PICKUP;
import static com.uber.support.Road.await;
import static com.uber.support.Road.is;
import static com.uber.support.Road.north;
import static com.uber.support.Road.pause;
import static org.assertj.core.api.Assertions.assertThat;

/** Who is asked, in which order, and what happens when nobody answers, two are too fast, or something breaks. */
class DispatchIT extends IntegrationTest {

    @Autowired
    MeterRegistry meters;
    @Autowired
    Road road;
    @Autowired
    Tracing tracing;
    @Autowired
    Trips trips;
    @Autowired
    DriverSearch search;
    @Autowired
    Dispatcher dispatcher;
    @Autowired
    Offers offers;
    @Autowired
    DriverLocks locks;
    @Autowired
    DispatchProperties properties;
    @Autowired
    Hexagons hexagons;
    @Autowired
    DriverPresence presence;
    @Autowired
    Rush rush;
    @Autowired
    @AsAdmin
    JdbcTemplate jdbc;
    @Autowired
    JdbcClient client;
    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    @Value("${local.server.port}")
    int port;

    UUID rider;

    @BeforeEach
    void setUp() {
        road.clear(GATEWAY);
        rider = road.rider();
    }

    private List<UUID> found() {
        return search.find("BLR", VehicleTier.MINI, PICKUP, List.of()).stream().map(Candidate::driverId).toList();
    }

    private UUID offeredTo(int n) {
        await("offer " + n, () -> GATEWAY.offers.size() >= n);
        return UUID.fromString(GATEWAY.offers.get(n - 1).getDriverId());
    }

    // --- who is found --------------------------------------------------------------------

    @Test
    void onlyWhoCanReallyComeIsFound() {
        UUID near = road.driver(VehicleTier.MINI, north(PICKUP, 300));
        UUID nearer = road.driver(VehicleTier.MINI, north(PICKUP, 100));
        UUID far = road.driver(VehicleTier.MINI, north(PICKUP, 3000));

        road.driver(VehicleTier.AUTO, PICKUP);                       // another kind of car
        road.driver(VehicleTier.MINI, north(PICKUP, 9000));          // in another part of the city
        UUID busy = road.driver(VehicleTier.MINI, PICKUP);
        jdbc.update("UPDATE drivers SET current_status = 'ON_TRIP', version = version + 1 WHERE driver_id = ?", busy);
        presence.sync(busy);
        UUID home = road.driver(VehicleTier.MINI, PICKUP);           // Redis has not heard of it yet
        jdbc.update("UPDATE drivers SET current_status = 'OFFLINE', version = version + 1 WHERE driver_id = ?", home);
        UUID suspended = road.driver(VehicleTier.MINI, PICKUP);
        jdbc.update("UPDATE drivers SET kyc_status = 'SUSPENDED', kyc_reason = 'x', current_status = 'OFFLINE', version = version + 1 WHERE driver_id = ?", suspended);
        UUID silent = road.driver(VehicleTier.MINI, PICKUP);         // no position for 30 s
        redis.opsForZSet().add("h3:drivers:{BLR}:" + hexagons.cellAt(PICKUP), silent.toString(), System.currentTimeMillis() - 1);
        UUID locked = road.driver(VehicleTier.MINI, PICKUP);         // is looking at another offer
        redis.opsForValue().set("driver:lock:{BLR}:" + locked, "x");
        UUID lost = road.driver(VehicleTier.MINI, PICKUP);           // in a hexagon, but without a place
        redis.delete("driver:loc:{BLR}:" + lost);

        assertThat(found()).containsExactly(nearer, near, far);
        assertThat(search.find("BLR", VehicleTier.MINI, PICKUP, List.of(nearer))).as("asked already").extracting(Candidate::driverId).containsExactly(near, far);
        assertThat(search.find("BLR", VehicleTier.PREMIER, PICKUP, List.of())).isEmpty();
    }

    /** Enough drivers next door: whoever is four kilometres away is not even looked at. */
    @Test
    void theOuterRingsAreForWhenThereAreTooFewInside() {
        for (int i = 0; i < 9; i++) {
            road.driver(VehicleTier.MINI, north(PICKUP, 10 * i));
        }
        UUID far = road.driver(VehicleTier.MINI, north(PICKUP, 3000));
        assertThat(found()).hasSize(10).contains(far);
        road.driver(VehicleTier.MINI, north(PICKUP, 200));
        assertThat(found()).hasSize(10).doesNotContain(far);
        // Four of the ten have just gone home. Six near ones are enough: still nobody looks further.
        jdbc.update("UPDATE drivers SET current_status = 'OFFLINE', version = version + 1 WHERE driver_id IN (SELECT driver_id FROM drivers WHERE current_status = 'AVAILABLE' AND driver_id <> ? LIMIT 4)", far);
        assertThat(found()).hasSize(6).doesNotContain(far);
    }

    /** The nearest in a straight line is on the wrong side of the railway. */
    @Test
    void whoIsThereFirstCountsAndNotWhoIsNearest() {
        UUID near = road.driver(VehicleTier.MINI, north(PICKUP, 100));
        UUID quick = road.driver(VehicleTier.MINI, north(PICKUP, 900));
        UUID noRoad = road.driver(VehicleTier.MINI, north(PICKUP, 200));
        Routes map = Mockito.mock(Routes.class);
        Mockito.when(map.durationsTo(Mockito.any(), Mockito.anyList())).thenAnswer(call -> {
            List<GeoPoint> from = call.getArgument(1);
            return from.stream().map(p -> Routes.meters(p, PICKUP) < 150 ? Long.valueOf(700) : Routes.meters(p, PICKUP) < 300 ? null : Long.valueOf(120)).toList();
        });
        List<Candidate> found = new DriverSearch(properties, redis, client, hexagons, map).find("BLR", VehicleTier.MINI, PICKUP, List.of());
        assertThat(found).containsExactly(new Candidate(quick, 120), new Candidate(near, 700));
        assertThat(found).extracting(Candidate::driverId).doesNotContain(noRoad);
    }

    // --- the offers --------------------------------------------------------------------------

    @Test
    void oneDriverAfterTheOtherIsAskedUntilSomebodyComes() {
        UUID first = road.driver(VehicleTier.MINI, north(PICKUP, 100));
        UUID second = road.driver(VehicleTier.MINI, north(PICKUP, 200));
        UUID noPhone = road.driver(VehicleTier.MINI, north(PICKUP, 300));
        road.disconnect(noPhone);
        UUID last = road.driver(VehicleTier.MINI, north(PICKUP, 400));
        TestApi api = new TestApi(port, redis);
        Account one = road.login(first);

        UUID trip = road.book(rider).tripId();
        assertThat(offeredTo(1)).isEqualTo(first);
        pause(300);
        assertThat(GATEWAY.offers).as("nobody else is asked meanwhile").hasSize(1);
        String offer = GATEWAY.offers.getFirst().getOfferId();
        assertThat(api.post("/api/v1/driver/offers/" + offer + "/decline", road.login(last).token(), Map.of()).status()).as("not theirs").isEqualTo(204);
        assertThat(redis.hasKey("driver:lock:{BLR}:" + first)).as("so nothing has changed").isTrue();
        long declined = System.nanoTime();
        assertThat(api.post("/api/v1/driver/offers/" + offer + "/decline", one.token(), Map.of()).status()).isEqualTo(204);

        assertThat(offeredTo(2)).isEqualTo(second);
        assertThat((System.nanoTime() - declined) / 1_000_000).as("at once").isLessThan(1500);
        assertThat(redis.hasKey("driver:lock:{BLR}:" + first)).as("free for another rider").isFalse();
        is(api.post("/api/v1/driver/offers/" + offer + "/accept", one.token(), Map.of()), 409, "OFFER_GONE");
        assertThat(api.post("/api/v1/driver/offers/" + offer + "/decline", one.token(), Map.of()).status()).as("twice").isEqualTo(204);

        // The second one says nothing, and the third is not connected.
        assertThat(offeredTo(3)).isEqualTo(last);
        PushRideOfferRequest third = GATEWAY.offers.get(2);
        assertThat(trips.accept(UUID.fromString(third.getOfferId()), last).status()).isEqualTo(TripStatus.DRIVER_ASSIGNED);
        assertThat(road.trip(trip)).isEqualTo("DRIVER_ASSIGNED");
        for (UUID driver : List.of(first, second, noPhone)) {
            assertThat(road.status(driver)).isEqualTo("AVAILABLE");
            assertThat(redis.hasKey("driver:lock:{BLR}:" + driver)).isFalse();
        }
        pause(3000);   // longer than an offer lasts
        assertThat(GATEWAY.offers).as("and that was it").hasSize(3);
    }

    /** Nobody at first; then a driver comes online. Nobody at all: the rider is told, and can book again. */
    /** A driver who has had enough for today does not answer the last offer either. The rider must not wait for that. */
    @Test
    void whoGoesOfflineGivesTheOfferBack() {
        UUID first = road.driver(VehicleTier.MINI, north(PICKUP, 100));
        UUID second = road.driver(VehicleTier.MINI, north(PICKUP, 200));
        UUID trip = road.book(rider).tripId();
        assertThat(offeredTo(1)).isEqualTo(first);
        long gone = System.nanoTime();
        assertThat(new TestApi(port, redis).put("/api/v1/driver/availability", road.login(first).token(), Map.of("online", false)).status()).isEqualTo(200);
        assertThat(offeredTo(2)).isEqualTo(second);
        assertThat((System.nanoTime() - gone) / 1_000_000).as("at once, not when the offer runs out").isLessThan(1_500);
        assertThat(jdbc.queryForObject("SELECT asked_driver_ids[1] FROM active_trips WHERE trip_id = ?", UUID.class, trip)).isEqualTo(first);
        assertThat(redis.hasKey("driver:lock:{BLR}:" + first)).isFalse();
    }

    @Test
    void theSearchGoesOnAndEndsByItself() {
        UUID trip = road.book(rider).tripId();
        road.connect(rider);
        pause(500);
        assertThat(road.trip(trip)).isEqualTo("REQUESTED");
        UUID driver = road.driver(VehicleTier.MINI, PICKUP);
        assertThat(offeredTo(1)).isEqualTo(driver);

        jdbc.update("UPDATE active_trips SET search_ends_at = now() WHERE trip_id = ?", trip);   // three minutes later
        await("the end", () -> road.trip(trip).equals("CANCELLED"));
        assertThat(jdbc.queryForMap("SELECT cancelled_by, cancellation_reason FROM trips WHERE trip_id = ?", trip))
                .containsEntry("cancelled_by", "SYSTEM").containsEntry("cancellation_reason", "NO_DRIVER_FOUND");
        await("told", () -> GATEWAY.events.stream().anyMatch(e -> e.getTargetUserId().equals(rider.toString()) && e.hasTripCancelled()));
        assertThat(GATEWAY.offers).as("asked once, not again").hasSize(1);
        assertThat(road.book(rider).status()).isEqualTo(TripStatus.REQUESTED);
    }

    @Test
    void aRiderWhoCancelsFreesTheDriverAtOnce() {
        UUID driver = road.driver(VehicleTier.MINI, PICKUP);
        Trip trip = road.book(rider);
        assertThat(offeredTo(1)).isEqualTo(driver);
        trips.cancel(trip.tripId(), rider, com.uber.trip.CancelReason.CHANGED_MIND);
        await("the offer is taken off the phone", () -> GATEWAY.events.stream().anyMatch(e -> e.getTargetUserId().equals(driver.toString()) && e.hasTripCancelled()));
        long started = System.nanoTime();
        road.book(road.rider());
        assertThat(offeredTo(2)).isEqualTo(driver);
        assertThat((System.nanoTime() - started) / 1_000_000).as("not only when the lock runs out").isLessThan(1500);
    }

    @Test
    void anAnswerThatComesTooLateIsRefused() {
        UUID driver = road.driver(VehicleTier.MINI, PICKUP);
        UUID trip = road.book(rider).tripId();
        UUID offer = UUID.fromString(offerId(1));
        jdbc.update("UPDATE active_trips SET offer_expires_at = now() - interval '1 ms', next_step_at = now() + interval '1 minute' WHERE trip_id = ?", trip);
        assertThat(refusal(offer, driver)).isEqualTo("OFFER_GONE");
        assertThat(road.status(driver)).isEqualTo("AVAILABLE");

        jdbc.update("UPDATE active_trips SET offer_expires_at = now() + interval '1 minute' WHERE trip_id = ?", trip);
        jdbc.update("UPDATE drivers SET current_status = 'OFFLINE', version = version + 1 WHERE driver_id = ?", driver);
        assertThat(refusal(offer, driver)).as("went home meanwhile").isEqualTo("DRIVER_NOT_AVAILABLE");
        assertThat(road.trip(trip)).isEqualTo("REQUESTED");
    }

    // --- when something breaks ------------------------------------------------------------------

    /** A step that fails in the middle is repeated a moment later. */
    @Test
    void aStepThatFailsIsRepeated() {
        road.driver(VehicleTier.MINI, PICKUP);
        jdbc.execute("ALTER TABLE active_trips ADD CONSTRAINT it_broken CHECK (offer_id IS NULL) NOT VALID");
        try {
            road.book(rider);
            pause(1000);
            assertThat(GATEWAY.offers).isEmpty();
        } finally {
            jdbc.execute("ALTER TABLE active_trips DROP CONSTRAINT it_broken");
        }
        long started = System.nanoTime();
        offeredTo(1);
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(2000);
    }

    /** After an outage everybody who has waited is due at once. They are served, but not all in one moment (see Pace). */
    @Test
    void anOutageMakesItCarefulAndThenEverybodyIsServed() {
        int riders = 60;
        for (int i = 0; i < riders; i++) {
            road.driver(VehicleTier.MINI, north(PICKUP, 25 * i));
        }
        jdbc.execute("ALTER TABLE active_trips ADD CONSTRAINT it_broken CHECK (offer_id IS NULL) NOT VALID");
        try {
            for (int i = 0; i < riders; i++) {
                road.book(road.rider());
            }
            await("only a few still try", () -> allowed() == 4);
            assertThat(GATEWAY.offers).isEmpty();
        } finally {
            jdbc.execute("ALTER TABLE active_trips DROP CONSTRAINT it_broken");
        }
        offeredTo(riders);
        assertThat(allowed()).as("it dares more again").isGreaterThan(20);
    }

    private double allowed() {
        return meters.get("dispatch.allowed").gauge().value();
    }

    /** Another pod has taken the trip and hangs in the middle of the search. Ten seconds later this one goes on. */
    @Test
    void aTripIsTakenOverWhenTheLeaseOfAPodEnds() throws Exception {
        CountDownLatch end = new CountDownLatch(1);
        CountDownLatch hangs = new CountDownLatch(1);
        DriverSearch slow = Mockito.mock(DriverSearch.class);
        Mockito.when(slow.find(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any())).thenAnswer(call -> {
            hangs.countDown();
            end.await();
            return List.of();
        });
        Dispatcher other = new Dispatcher(client, slow, offers, trips, presence, tracing, new Rush(), properties, new SimpleMeterRegistry());
        try {
            road.book(rider);
            for (int i = 0; i < 2000 && hangs.getCount() > 0; i++) {
                other.round();
                pause(5);
            }
            assertThat(hangs.getCount()).as("the other pod has it").isZero();
            long started = System.nanoTime();
            road.driver(VehicleTier.MINI, PICKUP);
            offeredTo(1);
            assertThat((System.nanoTime() - started) / 1_000_000).isBetween(8_000L, 12_000L);
        } finally {
            end.countDown();
            other.stop();
        }
    }

    /** The goal for the search counts from when it was due. The time it took itself would look fine while all pods are too busy to start. */
    @Test
    void theDelayCountsFromTheMomentSomebodyShouldHaveLooked() {
        Timer delay = meters.get("dispatch.delay").timer();
        double before = delay.totalTime(TimeUnit.SECONDS);
        UUID trip = road.book(rider).tripId();   // nobody drives, so it is looked at again and again
        jdbc.update("UPDATE active_trips SET next_step_at = now() - interval '40 seconds' WHERE trip_id = ?", trip);
        for (int i = 0; i < 100 && delay.totalTime(TimeUnit.SECONDS) - before < 40; i++) {
            pause(50);
        }
        assertThat(delay.totalTime(TimeUnit.SECONDS) - before).isBetween(40.0, 60.0);
    }

    /** A trip nobody had the time to look at: whoever is waiting for a driver already comes before new riders. */
    @Test
    void aSearchThatComesLateHoldsNewRidesBack() {
        UUID trip = road.book(rider).tripId();
        pause(1500);   // whatever a test before this one has left
        assertThat(rush.isOn()).as("looked at in time").isFalse();
        jdbc.update("UPDATE active_trips SET next_step_at = now() - interval '3 seconds' WHERE trip_id = ?", trip);
        await("the search was late", rush::isOn);
        await("and then not any more", () -> !rush.isOn());
    }

    /** The pod was not dead, it only hung for longer than its lease. When it wakes up, the trip is not its any more. */
    @Test
    void aPodThatWakesUpTooLateChangesNothing() {
        UUID trip = road.book(rider).tripId();
        UUID driver = road.driver(VehicleTier.MINI, north(PICKUP, 5000));   // too far to be found by the others
        jdbc.update("UPDATE active_trips SET next_step_at = now() + interval '1 minute' WHERE trip_id = ?", trip);
        double done = offers.count(Offers.Result.MADE).count();
        Search late = new Search(trip, "BLR", VehicleTier.MINI, PICKUP.lat(), PICKUP.lng(), PICKUP.lat(), PICKUP.lng(), 100, "INR",
                Instant.now().minusSeconds(3), "", null, null, false, null, 0);
        assertThat(offers.make(late, new Candidate(driver, 60))).isEqualTo(Offers.Result.TRIP_GONE);
        assertThat(GATEWAY.offers).isEmpty();
        assertThat(offers.count(Offers.Result.MADE).count()).isEqualTo(done);
        assertThat(redis.hasKey("driver:lock:{BLR}:" + driver)).as("nobody is kept for nothing").isFalse();
        assertThat(road.count("SELECT count(*) FROM active_trips WHERE offer_id IS NOT NULL")).isZero();
    }

    /** Our lock has run out and the driver looks at the offer of another trip: that lock must stay. */
    @Test
    void onlyTheOwnLockIsTakenAway() {
        UUID driver = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        assertThat(locks.take("BLR", driver, first, Duration.ofMillis(100))).isTrue();
        assertThat(locks.take("BLR", driver, second, Duration.ofSeconds(10))).as("taken").isFalse();
        pause(150);
        assertThat(locks.take("BLR", driver, second, Duration.ofSeconds(10))).as("it ran out by itself").isTrue();
        locks.release("BLR", driver, first);
        assertThat(redis.opsForValue().get("driver:lock:{BLR}:" + driver)).isEqualTo(second.toString());
        locks.release("BLR", driver, second);
        assertThat(redis.hasKey("driver:lock:{BLR}:" + driver)).isFalse();
    }

    /** A gateway that hangs costs 300 ms, not the search. */
    @Test
    void aPhoneThatIsNotReachedCostsOnlyAMoment() {
        UUID hanging = road.driver(VehicleTier.MINI, PICKUP);
        UUID next = road.driver(VehicleTier.MINI, north(PICKUP, 300));
        GATEWAY.delivery = o -> o.getDriverId().equals(hanging.toString()) ? null : DeliveryStatus.DELIVERY_STATUS_DELIVERED;
        long started = System.nanoTime();
        UUID trip = road.book(rider).tripId();
        assertThat(offeredTo(1)).isEqualTo(hanging);
        assertThat(offeredTo(2)).isEqualTo(next);
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(2000);
        assertThat(redis.hasKey("driver:lock:{BLR}:" + hanging)).isFalse();
        assertThat(road.count("SELECT cardinality(asked_driver_ids) FROM active_trips WHERE trip_id = ?", trip)).as("they never saw it, so they may be asked again").isZero();
    }

    /** Redis restarts and forgets the lock. The database still knows that this driver looks at an offer. */
    @Test
    void withoutTheLockInRedisADriverStillGetsOneOffer() {
        UUID driver = road.driver(VehicleTier.MINI, PICKUP);
        road.book(rider);
        assertThat(offeredTo(1)).isEqualTo(driver);
        redis.delete("driver:lock:{BLR}:" + driver);
        UUID second = road.book(road.rider()).tripId();
        pause(800);
        assertThat(GATEWAY.offers).hasSize(1);
        assertThat(road.count("SELECT count(*) FROM active_trips WHERE offer_driver_id = ?", driver)).isEqualTo(1);
        assertThat(road.trip(second)).isEqualTo("REQUESTED");
        dispatcher.decline(UUID.fromString(offerId(1)), driver);
        assertThat(offeredTo(2)).as("now it is the turn of the second rider").isEqualTo(driver);
        assertThat(GATEWAY.offers.get(1).getTripId()).isEqualTo(second.toString());
    }

    /**
     * Roadmap: hundreds of riders book at once around a few drivers, and Redis loses
     * everything in between. Nobody drives two riders, and no rider gets two drivers.
     */
    @Test
    void aCrowdOfRidersAndAFewDrivers() throws Exception {
        int riders = 300;
        List<UUID> drivers = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            drivers.add(road.driver(VehicleTier.MINI, north(PICKUP, 25 * i)));
        }
        List<UUID> people = new ArrayList<>();
        for (int i = 0; i < riders; i++) {
            people.add(road.rider());
        }
        Set<UUID> driving = ConcurrentHashMap.newKeySet();
        AtomicInteger twice = new AtomicInteger();
        AtomicInteger rides = new AtomicInteger();
        AtomicInteger unexpected = new AtomicInteger();
        GATEWAY.onOffer = offer -> {
            UUID driver = UUID.fromString(offer.getDriverId());
            pause(ThreadLocalRandom.current().nextInt(60));
            UUID id = UUID.fromString(offer.getOfferId());
            int mood = ThreadLocalRandom.current().nextInt(10);
            if (mood == 0) {
                dispatcher.decline(id, driver);
                return;
            }
            try {
                Trip trip = trips.accept(id, driver);
                if (!driving.add(driver)) {
                    twice.incrementAndGet();
                }
                pause(ThreadLocalRandom.current().nextInt(100));
                driving.remove(driver);
                trips.cancel(trip.tripId(), driver, com.uber.trip.CancelReason.OTHER);   // a very short ride
                rides.incrementAndGet();
            } catch (ApiException e) {
                if (!Set.of("OFFER_GONE", "DRIVER_NOT_AVAILABLE").contains(e.code())) {
                    unexpected.incrementAndGet();
                }
            }
        };
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            people.forEach(p -> pool.execute(() -> road.bookPatiently(p)));
            pool.execute(() -> {
                for (int i = 0; i < 4; i++) {
                    pause(700);
                    whateverRedisSays(() -> redis.delete(redis.keys("driver:*")));
                    whateverRedisSays(() -> redis.delete(redis.keys("h3:drivers:*")));
                    // The next position of every phone, five seconds later in real life.
                    for (int d = 0; d < drivers.size(); d++) {
                        UUID driver = drivers.get(d);
                        GeoPoint at = north(PICKUP, 25 * d);
                        presence.sync(driver);
                        whateverRedisSays(() -> road.at(driver, at));
                    }
                }
            });
        }
        await("most have been driven", () -> rides.get() >= riders * 0.8);
        GATEWAY.onOffer = offer -> { };
        pause(300);
        assertThat(twice).as("two riders in one car").hasValue(0);
        assertThat(unexpected).hasValue(0);
        assertThat(road.count("""
                SELECT count(*) FROM (SELECT aggregate_id FROM outbox_events WHERE event_type = 'DriverAssigned' GROUP BY 1 HAVING count(*) > 1) x"""))
                .as("trips with two drivers").isZero();
        // The same from the times in the database: two trips of one driver never overlap.
        assertThat(road.count("""
                SELECT count(*) FROM trips a JOIN trips b ON a.driver_id = b.driver_id AND a.trip_id < b.trip_id
                WHERE a.rider_id = ANY(?::uuid[]) AND b.rider_id = ANY(?::uuid[])
                  AND a.assigned_at < coalesce(b.cancelled_at, 'infinity') AND b.assigned_at < coalesce(a.cancelled_at, 'infinity')""",
                array(people), array(people))).isZero();
        assertThat(road.count("SELECT count(*) FROM trips WHERE rider_id = ANY(?::uuid[])", array(people))).isEqualTo(riders);
        assertThat(road.count("SELECT count(*) FROM drivers d WHERE current_status = 'ON_TRIP' AND NOT EXISTS (SELECT 1 FROM active_trips a WHERE a.driver_id = d.driver_id)"))
                .as("busy without a trip").isZero();
    }

    // --- helpers -----------------------------------------------------------------------------------

    /** A phone sends its position again and again. On a slow computer the circuit breaker may be open for a moment. */
    private static void whateverRedisSays(Runnable work) {
        await("Redis", () -> {
            try {
                work.run();
                return true;
            } catch (DataAccessException e) {
                return false;
            }
        });
    }

    private String offerId(int n) {
        offeredTo(n);
        return GATEWAY.offers.get(n - 1).getOfferId();
    }

    private String refusal(UUID offer, UUID driver) {
        try {
            trips.accept(offer, driver);
            return "accepted";
        } catch (ApiException e) {
            return e.code();
        }
    }

    private static String array(List<UUID> ids) {
        return "{" + String.join(",", ids.stream().map(UUID::toString).toList()) + "}";
    }
}
