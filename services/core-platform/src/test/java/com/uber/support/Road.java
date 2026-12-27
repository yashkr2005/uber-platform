package com.uber.support;

import com.uber.auth.token.AccessTokens;
import com.uber.auth.user.UserRepository;
import com.uber.common.id.UuidV7;
import com.uber.common.resilience.Outages;
import com.uber.driver.DriverPresence;
import com.uber.gateway.GatewayClient;
import com.uber.grpc.dispatch.v1.PushRideOfferRequest;
import com.uber.pricing.Quotes;
import com.uber.pricing.VehicleTier;
import com.uber.routing.GeoPoint;
import com.uber.routing.Hexagons;
import com.uber.support.TestApi.Account;
import com.uber.support.TestApi.Answer;
import com.uber.trip.Bookings;
import com.uber.trip.Trip;
import com.uber.trip.TripViews;
import com.uber.trip.Trips;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Riders and drivers on the road, without the way through sign-up (150 ms each for
 * the password). Drivers are put into Redis exactly as location-gateway does it; its
 * own tests use the same names.
 */
@TestComponent
public class Road {

    public static final GeoPoint PICKUP = new GeoPoint(12.9716, 77.5946);   // MG Road
    public static final GeoPoint DROP = new GeoPoint(12.9352, 77.6245);

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final DriverPresence presence;
    private final Hexagons hexagons;
    private final Quotes quotes;
    private final Bookings bookings;
    private final Trips trips;
    private final TripViews views;
    private final AccessTokens tokens;
    private final UserRepository users;
    private final GatewayClient client;
    private FakeGateway gateway;
    private boolean connected;

    public Road(@AsAdmin JdbcTemplate jdbc, @AsAdmin StringRedisTemplate redis, DriverPresence presence, Hexagons hexagons, Quotes quotes, Bookings bookings,
                Trips trips, TripViews views, AccessTokens tokens, UserRepository users, GatewayClient client) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.presence = presence;
        this.hexagons = hexagons;
        this.quotes = quotes;
        this.bookings = bookings;
        this.trips = trips;
        this.views = views;
        this.tokens = tokens;
        this.users = users;
        this.client = client;
    }

    /** Nobody on the road, no trip going on, no event waiting. */
    public void clear(FakeGateway gateway) {
        this.gateway = gateway;
        jdbc.update("DELETE FROM active_trips");
        jdbc.update("DELETE FROM safety_cases");
        jdbc.update("DELETE FROM tracking_stops");
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("UPDATE drivers SET current_status = 'OFFLINE', version = version + 1 WHERE current_status <> 'OFFLINE'");
        for (String keys : new String[]{"driver:*", "h3:drivers:*", "ws:conn:*", "trip:*"}) {
            redis.delete(redis.keys(keys));
        }
        redis.opsForValue().set("trip:live:checked", "1", Duration.ofMinutes(10));   // LiveTracking's own round would add calls to those a test counts
        gateway.reset();
        if (!connected) {
            // The first call of a cold program can take longer than its limit. The driver has then seen an offer that is already taken back.
            await("a connection to the gateway", () -> client.track(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), true));
            connected = true;
            gateway.reset();
        }
    }

    public UUID rider() {
        return user("RIDER", "Asha Rao");
    }

    public UUID admin() {
        return user("ADMIN", "Admin");
    }

    private UUID user(String role, String name) {
        return jdbc.queryForObject("""
                INSERT INTO users (role, phone_hash, phone_encrypted, full_name, password_hash, city_id)
                VALUES (?, encode(sha256(gen_random_uuid()::text::bytea), 'hex'), decode(repeat('ab', 40), 'hex'), ?, 'h', 'BLR') RETURNING id""",
                UUID.class, role, name);
    }

    /** Approved, free, with a phone that is connected to the gateway and sends its position. */
    public UUID driver(VehicleTier tier, GeoPoint at) {
        UUID id = user("DRIVER", "Ravi Kumar");
        jdbc.update("""
                INSERT INTO drivers (driver_id, city_id, vehicle_tier, vehicle_plate, vehicle_model, license_number_hash, kyc_status, current_status)
                VALUES (?, 'BLR', ?, upper(right(replace(?::text, '-', ''), 15)), 'WagonR', encode(sha256(?::text::bytea), 'hex'), 'APPROVED', 'AVAILABLE')""",
                id, tier.name(), id, id);
        presence.sync(id);
        connect(id);
        at(id, at);
        return id;
    }

    public void connect(UUID user) {
        redis.opsForValue().set("ws:conn:{" + user + "}", gateway.address() + " c1 " + System.currentTimeMillis(), Duration.ofMinutes(5));
    }

    public void disconnect(UUID user) {
        redis.delete("ws:conn:{" + user + "}");
    }

    /** What the script in location-gateway/internal/location/store.go writes; here it lasts longer than 30 s. */
    public void at(UUID driver, GeoPoint point) {
        String cell = hexagons.cellAt(point);
        redis.opsForHash().putAll("driver:loc:{BLR}:" + driver, Map.of("lat", "" + point.lat(), "lng", "" + point.lng(), "h3", cell,
                "seen_ms", "" + System.currentTimeMillis()));
        redis.opsForZSet().add("h3:drivers:{BLR}:" + cell, driver.toString(), System.currentTimeMillis() + 600_000);
        redis.opsForValue().set("driver:last:{BLR}:" + driver,
                point.lat() + " " + point.lng() + " " + cell + " 0 " + System.currentTimeMillis(), Duration.ofMinutes(15));
    }

    /** So many metres to the north. */
    public static GeoPoint north(GeoPoint from, double meters) {
        return new GeoPoint(from.lat() + meters / 111_195, from.lng());
    }

    /** A driver who has signed up over HTTP, with a real phone number: approved and on the road. */
    public void ready(UUID driver, GeoPoint at) {
        jdbc.update("UPDATE drivers SET kyc_status = 'APPROVED', kyc_reason = NULL, current_status = 'AVAILABLE', version = version + 1 WHERE driver_id = ?", driver);
        presence.sync(driver);
        connect(driver);
        at(driver, at);
    }

    /** Booked, and taken by this driver: the only free one near the pickup. */
    public UUID accepted(UUID rider, UUID driver) {
        UUID trip = book(rider).tripId();
        await("an offer", () -> offer(trip) != null);
        trips.accept(UUID.fromString(offer(trip).getOfferId()), driver);
        return trip;
    }

    private PushRideOfferRequest offer(UUID trip) {
        return gateway.offers.stream().filter(offer -> offer.getTripId().equals(trip.toString())).findFirst().orElse(null);
    }

    /** With the passenger in the car. */
    public UUID started(UUID rider, UUID driver) {
        UUID trip = accepted(rider, driver);
        trips.start(trip, driver, views.of(trips.arrive(trip, driver), rider).ridePin());
        return trip;
    }

    /** A trip of the past, as it is found in the history. */
    public UUID ended(UUID rider, UUID driver, Instant at, String status) {
        UUID id = new UUID(UuidV7.lowerBound(at).getMostSignificantBits(), UuidV7.next().getLeastSignificantBits());
        Timestamp time = Timestamp.from(UuidV7.timestamp(id));
        boolean completed = status.equals("COMPLETED");
        jdbc.update("""
                INSERT INTO trips (trip_id, created_at, rider_id, driver_id, city_id, vehicle_tier, status, pickup_lat, pickup_lng, drop_lat, drop_lng,
                                   pickup_h3_index, currency, estimated_fare, final_fare, quote_token_hash, assigned_at, started_at, completed_at, cancelled_at, cancelled_by)
                VALUES (?, ?, ?, ?, 'BLR', 'MINI', ?, ?, ?, 12.9, 77.6, '8861892585fffff', 'INR', 10500, ?, repeat('a', 64), ?, ?, ?, ?, ?)""",
                id, time, rider, driver, status, PICKUP.lat(), PICKUP.lng(), completed ? 10_500 : 0, time, completed ? time : null,
                completed ? time : null, completed ? null : time, completed ? null : "RIDER");
        return id;
    }

    public Trip book(UUID rider) {
        return book(rider, VehicleTier.MINI);
    }

    public Trip book(UUID rider, VehicleTier tier) {
        return bookings.book(rider, key(), quote(rider), tier).trip();
    }

    /** Like an app on a busy evening: a request that was turned away is sent again, with the same key. */
    public Trip bookPatiently(UUID rider) {
        String key = key();
        String quote = quote(rider);
        for (int tries = 0; ; tries++) {
            try {
                return bookings.book(rider, key, quote, VehicleTier.MINI).trip();
            } catch (RuntimeException e) {
                if (tries == 10 || !Outages.isOutage(e)) {
                    throw e;
                }
                pause(200);
            }
        }
    }

    public String quote(UUID rider) {
        return quotes.create(rider, PICKUP, DROP).token();
    }

    public static String key() {
        return UUID.randomUUID().toString();
    }

    /** Logged in, for calls over HTTP. */
    public Account login(UUID user) {
        return new Account(user, "", tokens.issue(users.findById(user).orElseThrow()).token());
    }

    public String status(UUID driver) {
        return jdbc.queryForObject("SELECT current_status FROM drivers WHERE driver_id = ?", String.class, driver);
    }

    public String trip(UUID trip) {
        return jdbc.queryForObject("SELECT status FROM trips WHERE trip_id = ?", String.class, trip);
    }

    public long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    public List<String> events(UUID trip) {
        return jdbc.queryForList("SELECT event_type FROM outbox_events WHERE aggregate_id = ? ORDER BY seq", String.class, trip);
    }

    public static void await(String what, BooleanSupplier done) {
        for (int i = 0; i < 300; i++) {
            if (done.getAsBoolean()) {
                return;
            }
            pause(50);
        }
        throw new AssertionError("not within 15 s: " + what);
    }

    public static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    public static void is(Answer answer, int status, String code) {
        assertThat(answer.status()).as(answer.text()).isEqualTo(status);
        assertThat(answer.code()).as(answer.text()).isEqualTo(code);
    }
}
