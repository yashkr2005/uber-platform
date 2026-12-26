package com.uber.pricing.surge;

import com.uber.pricing.PricingProperties;
import com.uber.pricing.Quote;
import com.uber.pricing.Quotes;
import com.uber.pricing.VehicleTier;
import com.uber.pricing.surge.Sightings.Who;
import com.uber.routing.GeoPoint;
import com.uber.routing.Hexagons;
import com.uber.support.IntegrationTest;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Answer;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.RecordsToDelete;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;

/** Surge from a driver's position in a real Kafka to the price on a rider's phone. The rounds are run by hand. */
@ExtendWith(OutputCaptureExtension.class)
class SurgeIT extends IntegrationTest {

    private static final String CITY = "BLR";
    private static final GeoPoint STADIUM = new GeoPoint(12.9788, 77.5996);
    private static final GeoPoint FAR_AWAY = new GeoPoint(12.80, 77.40);
    private static final GeoPoint HOME = new GeoPoint(12.9352, 77.6245);

    @Autowired
    Quotes quotes;
    @Autowired
    RiderDemand demand;
    @Autowired
    Sightings sightings;
    @Autowired
    SurgeRounds rounds;
    @Autowired
    Surge surge;
    @Autowired
    SurgeCalculator calculator;
    @Autowired
    Hexagons hexagons;
    @Autowired
    PricingProperties pricing;
    @Autowired
    JsonMapper json;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    JdbcClient jdbcClient;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    MeterRegistry meters;
    @Autowired
    KafkaListenerEndpointRegistry listeners;
    @Value("${local.server.port}")
    int port;

    KafkaProducer<String, String> kafka;
    String record;
    String stadium;

    @BeforeEach
    void setUp() throws Exception {
        clean();
        redis.opsForValue().set("surge:{BLR}:round", "the test", Duration.ofMinutes(10));   // no rounds but ours
        jdbc.update("UPDATE drivers SET current_status = 'OFFLINE'");
        kafka = new KafkaProducer<>(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()), new StringSerializer(), new StringSerializer());
        record = Files.readString(Path.of("../../api/testdata/driver-location.json")).trim();
        stadium = hexagons.cellAt(STADIUM);
        assertThat(quote(UUID.randomUUID(), STADIUM).surgePercent()).as("before each test").isEqualTo(100);
        demand.write();
        redis.delete(redis.keys("surge:{BLR}:riders:*"));
    }

    @AfterEach
    void clean() {
        demand.write();
        Set<String> keys = redis.keys("surge:{BLR}*");
        redis.delete(keys);
        redis.opsForValue().set(Surge.key(CITY), "{\"atMs\":0,\"known\":true,\"percents\":{}}");
        surge.refresh();
        redis.delete(Surge.key(CITY));
        jdbc.update("UPDATE drivers SET current_status = 'OFFLINE'");
        if (kafka != null) {
            kafka.close();
        }
    }

    /** A concert ends: 30 riders, 2 free drivers. The price rises by at most 0.2 per round, only there, and quotes already given hold. */
    @Test
    void aCrowdRaisesThePriceStepByStep() {
        List<UUID> drivers = drivers(2, "AVAILABLE");
        drivers.forEach(id -> position(id, stadium, now()));
        awaitSeen(drivers);
        UUID early = UUID.randomUUID();
        Quotes.Signed before = quotes.create(early, STADIUM, HOME);
        crowd(30, STADIUM);

        for (int percent : new int[]{120, 140, 160}) {
            round();
            Quote quote = quote(UUID.randomUUID(), STADIUM);
            assertThat(quote.surgePercent()).isEqualTo(percent);
            quote.amounts().forEach((tier, amount) -> assertThat(amount).as("%s at %d%%", tier, percent)
                    .isBetween((before.quote().amounts().get(tier) * percent) / 100 - 100, (before.quote().amounts().get(tier) * percent) / 100 + 100));
        }
        assertThat(quote(UUID.randomUUID(), FAR_AWAY).surgePercent()).isEqualTo(100);
        assertThat(meters.get("surge.active").tag("city", CITY).gauge().value()).isEqualTo(1);
        assertThat(meters.get("surge.max").tag("city", CITY).gauge().value()).isEqualTo(1.6);
        assertThat(meters.get("surge.hexagons").tag("city", CITY).gauge().value()).isGreaterThan(1);
        assertThat(quotes.redeem(before.token(), early, VehicleTier.MINI, UUID.randomUUID()).amounts()).isEqualTo(before.quote().amounts());

        TestApi api = new TestApi(port, redis);
        Answer answer = api.post("/api/v1/quotes", api.rider().token(), Map.of("pickupLat", STADIUM.lat(), "pickupLng", STADIUM.lng(),
                "dropLat", HOME.lat(), "dropLng", HOME.lng()));
        assertThat(answer.text()).as("the rider is told").contains("\"surge\":1.60");
    }

    /** They drive around the stadium, but with a rider in the car. */
    @Test
    void onlyFreeDriversAreSupply() {
        List<UUID> free = drivers(20, "AVAILABLE");
        List<UUID> busy = drivers(20, "ON_TRIP");
        Stream.concat(free.stream(), busy.stream()).forEach(id -> position(id, stadium, now()));
        awaitSeen(free);
        awaitSeen(busy);
        crowd(30, STADIUM);
        assertThat(round().percents()).as("30 riders, 20 free drivers").isEmpty();
        jdbc.update("UPDATE drivers SET current_status = 'ON_TRIP' WHERE current_status = 'AVAILABLE' AND driver_id <> ?", free.getFirst());
        assertThat(round().percents()).as("30 riders, 1 free driver, 39 busy ones").containsKey(stadium);
    }

    /** Kafka or a gateway is down: from the positions alone it looks as if all drivers had gone home. */
    @Test
    void silenceIsNotAShortage() {
        List<UUID> drivers = drivers(10, "AVAILABLE");
        crowd(100, STADIUM);
        SurgeMap silent = round();
        assertThat(silent.known()).isFalse();
        assertThat(silent.percents()).isEmpty();
        assertThat(quote(UUID.randomUUID(), STADIUM).surgePercent()).isEqualTo(100);
        assertThat(meters.get("surge.active").tag("city", CITY).gauge().value()).as("an alert reads this").isZero();

        drivers.subList(0, 6).forEach(id -> position(id, stadium, now()));
        awaitSeen(drivers.subList(0, 6));
        assertThat(round().known()).as("6 of 10 heard of").isFalse();
        position(drivers.get(6), stadium, now());
        awaitSeen(drivers.subList(6, 7));
        assertThat(round().known()).as("7 of 10").isTrue();
        assertThat(quote(UUID.randomUUID(), STADIUM).surgePercent()).isEqualTo(120);
    }

    @Test
    void everybodyCountsOnceWhereTheyWereLast() {
        UUID driver = drivers(1, "AVAILABLE").getFirst();
        List<String> around = hexagons.rings(stadium, 1).get(1);
        around.forEach(cell -> position(driver, cell, now()));
        position(driver, stadium, now());
        await(() -> stadium.equals(seen().get(driver.toString())));
        assertThat(seen()).hasSize(1);
        long minute = 29_000_000;   // seen on both sides of a full minute
        sightings.add(Who.DRIVERS, CITY, minute, Map.of("d", "now"));
        sightings.add(Who.DRIVERS, CITY, minute - 1, Map.of("d", "before", "e", "only before"));
        sightings.add(Who.DRIVERS, CITY, minute - 2, Map.of("f", "too long ago"));
        assertThat(sightings.latest(Who.DRIVERS, CITY, minute, 2)).isEqualTo(Map.of("d", "now", "e", "only before"));

        UUID curious = UUID.randomUUID();
        for (int i = 0; i < 60; i++) {
            quote(curious, new GeoPoint(12.90 + i * 0.002, 77.60));
        }
        demand.write();
        assertThat(sightings.latest(Who.RIDERS, CITY, Sightings.minute(now()), SurgeRounds.RIDER_MINUTES)).hasSize(1)
                .containsEntry(curious.toString(), hexagons.cellAt(new GeoPoint(12.90 + 59 * 0.002, 77.60)));
        assertThat(round().percents()).as("one rider with a busy thumb").isEmpty();
    }

    /** Whatever is in the topic: the good records count, the rest is counted, and no position reaches the log. */
    @Test
    void oldAndBrokenRecordsAreSkipped(CapturedOutput log) {
        double old = positions("old");
        double unreadable = positions("unreadable");
        List<UUID> drivers = drivers(3, "AVAILABLE");
        position(drivers.get(0), stadium, now() - 130_000);
        position(drivers.get(1), stadium, now() + 90_000);
        List<String> broken = List.of("", "null", "[]", "{", "{}", "not json 12.9716", record.replace("8860145b49fffff", "12.9716,77.5946"),
                record.replace("BLR", "BLR}:x"), record.replace("\"h3\"", "\"h3_cell\""), record.replace("1798300000000", "\"soon\""));
        broken.forEach(value -> kafka.send(new ProducerRecord<>("driver.location", "k", value)));
        kafka.send(new ProducerRecord<>("driver.location", "k", null));
        position(drivers.get(2), stadium, now());
        awaitSeen(List.of(drivers.get(2)));
        await(() -> positions("unreadable") - unreadable == broken.size() + 1 && positions("old") - old == 2);
        assertThat(seen()).containsOnlyKeys(drivers.get(2).toString());
        assertThat(log.getAll()).contains("surge_positions_unreadable").doesNotContain("12.9716", "77.5946", drivers.get(2).toString());
    }

    /** After an outage of hours nobody works through hours of positions first. */
    @Test
    void readingBeginsTwoMinutesAgo() throws Exception {
        UUID driver = drivers(1, "AVAILABLE").getFirst();
        double old = positions("old");
        var listener = listeners.getListenerContainer("surge");
        listener.stop();
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {   // the fresh records of the other tests
            admin.deleteRecords(IntStream.range(0, 12).boxed().collect(Collectors.toMap(p -> new TopicPartition("driver.location", p),
                    p -> RecordsToDelete.beforeOffset(-1)))).all().get();
        }
        for (int i = 0; i < 500; i++) {
            position(driver, stadium, now() - 3_600_000 + i);
        }
        position(driver, stadium, now() - 30_000);
        kafka.flush();
        listener.start();
        awaitSeen(List.of(driver));
        assertThat(positions("old") - old).as("old records read").isZero();
    }

    @Test
    void anOldOrBrokenResultMeansTheNormalPrice() {
        redis.opsForValue().set(Surge.key(CITY), result(now() - 119_000 + 5_000));
        surge.refresh();
        assertThat(surge.percentAt(CITY, stadium)).isEqualTo(150);
        redis.opsForValue().set(Surge.key(CITY), result(now() - 120_000));
        surge.refresh();
        assertThat(surge.percentAt(CITY, stadium)).as("two minutes old").isEqualTo(100);
        for (String broken : List.of("", "{", "{}", "null", "[]")) {
            redis.opsForValue().set(Surge.key(CITY), broken);
            surge.refresh();
            assertThat(surge.percentAt(CITY, stadium)).as(broken).isEqualTo(100);
        }
    }

    private String result(long atMs) {
        return "{\"atMs\":" + atMs + ",\"known\":true,\"percents\":{\"" + stadium + "\":150}}";
    }

    /** Ten pods look at the same moment: one round, or the price would take ten steps at once. */
    @Test
    void onePodCalculatesForAll() {
        // A city of its own: the app's scheduler looks after BLR.
        var city = new PricingProperties(pricing.quote(), pricing.surge(), Map.of("TST", pricing.cities().get(CITY)));
        Sightings watched = Mockito.spy(sightings);
        try (ExecutorService pods = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) {
                SurgeRounds pod = new SurgeRounds(city, watched, calculator, jdbcClient, redis, json);
                pods.submit(pod::runIfDue);
            }
        }
        Mockito.verify(watched, Mockito.times(1)).latest(eq(Who.DRIVERS), any(), anyLong(), anyInt());
        assertThat(redis.getExpire("surge:{TST}:round")).isBetween(20L, 29L);
    }

    @Test
    void whoWasWhereIsForgottenAfterTenMinutes() {
        List<UUID> drivers = drivers(1, "AVAILABLE");
        position(drivers.getFirst(), stadium, now());
        awaitSeen(drivers);
        crowd(1, STADIUM);
        round();
        Set<String> keys = redis.keys("surge:{BLR}*");
        keys.remove("surge:{BLR}:round");
        assertThat(keys).hasSizeGreaterThanOrEqualTo(3)
                .allSatisfy(key -> assertThat(redis.getExpire(key)).as(key).isBetween(1L, 600L));
    }

    // --- helpers -----------------------------------------------------------------------

    private static long now() {
        return System.currentTimeMillis();
    }

    private List<UUID> drivers(int count, String status) {
        String batch = UUID.randomUUID().toString();
        return jdbc.queryForList("""
                WITH u AS (INSERT INTO users (role, phone_hash, phone_encrypted, full_name, password_hash, city_id)
                    SELECT 'DRIVER', encode(sha256((? || i)::bytea), 'hex'), decode(repeat('ab', 40), 'hex'), 'D', 'h', 'BLR'
                    FROM generate_series(1, ?) i RETURNING id)
                INSERT INTO drivers (driver_id, city_id, vehicle_tier, vehicle_plate, vehicle_model, license_number_hash, kyc_status, current_status)
                SELECT id, 'BLR', 'AUTO', upper(right(replace(id::text, '-', ''), 15)), 'Bajaj', encode(sha256(id::text::bytea), 'hex'), 'APPROVED', ?
                FROM u RETURNING driver_id""", UUID.class, batch, count, status);
    }

    /** Exactly what location-gateway writes: its test compares with the same file. */
    private void position(UUID driver, String cell, long seenMs) {
        String value = record.replace("0198c0de-0000-7000-8000-000000000001", driver.toString()).replace("8860145b49fffff", cell)
                .replace("1798300000000", Long.toString(seenMs));
        kafka.send(new ProducerRecord<>("driver.location", null, seenMs, driver.toString(), value));
    }

    private void crowd(int riders, GeoPoint at) {
        IntStream.range(0, riders).forEach(i -> quote(UUID.randomUUID(), at));
        demand.write();
    }

    private Quote quote(UUID rider, GeoPoint from) {
        return quotes.create(rider, from, HOME).quote();
    }

    /** What happens every 30 seconds, and then every 5 on each pod. */
    private SurgeMap round() {
        SurgeMap result = rounds.run(CITY, now());
        surge.refresh();
        return result;
    }

    private double positions(String result) {
        return meters.get("surge.positions").tag("result", result).counter().count();
    }

    private Map<String, String> seen() {
        return sightings.latest(Who.DRIVERS, CITY, Sightings.minute(now()), SurgeRounds.DRIVER_MINUTES);
    }

    private void awaitSeen(List<UUID> drivers) {
        kafka.flush();
        await(() -> seen().keySet().containsAll(drivers.stream().map(UUID::toString).toList()));
    }

    private static void await(BooleanSupplier condition) {
        for (int i = 0; i < 300; i++) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("nothing happened within 30 s");
    }
}
