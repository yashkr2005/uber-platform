-- =============================================================================
-- V4 guardrail tests: one active trip per rider and driver, one offer per driver,
-- one trip per booking request and quote, the order of the outbox.
-- Uses rider ...201 and driver ...202 of 02_v2_trips_ledger_outbox_test.sql.
-- =============================================================================

\warn ''
\warn '== V4: active_trips ========================================================='

-- A second rider, a second driver, and three trips that look for a driver.
INSERT INTO users (id, role, phone_hash, phone_encrypted, full_name, password_hash, city_id)
VALUES ('01940000-0000-7000-8000-000000000401', 'RIDER', repeat('41', 32), decode(repeat('ab', 40), 'hex'), 'Meera Iyer', 'h', 'BLR'),
       ('01940000-0000-7000-8000-000000000402', 'RIDER', repeat('42', 32), decode(repeat('ab', 40), 'hex'), 'Arjun Nair', 'h', 'BLR');

CREATE FUNCTION pg_temp.new_trip(p_rider uuid) RETURNS uuid LANGUAGE sql AS
$$
INSERT INTO trips (trip_id, created_at, rider_id, city_id, vehicle_tier, pickup_lat, pickup_lng, drop_lat, drop_lng,
                   pickup_h3_index, currency, estimated_fare, quote_token_hash)
SELECT id, uuid_v7_to_timestamptz(id), p_rider, 'BLR', 'MINI', 12.9716, 77.5946, 12.9352, 77.6245,
       '8860145b49fffff', 'INR', 24500, repeat('c', 64)
FROM (SELECT uuid_generate_v7() AS id) AS new
RETURNING trip_id
$$;

SELECT set_config('test.a', pg_temp.new_trip('01940000-0000-7000-8000-000000000201')::text, true),
       set_config('test.b', pg_temp.new_trip('01940000-0000-7000-8000-000000000401')::text, true),
       set_config('test.c', pg_temp.new_trip('01940000-0000-7000-8000-000000000201')::text, true);

INSERT INTO active_trips (rider_id, trip_id, trip_created_at, search_ends_at)
SELECT rider_id, trip_id, created_at, now() + interval '3 minutes'
FROM trips WHERE trip_id IN (current_setting('test.a')::uuid, current_setting('test.b')::uuid);

SELECT pg_temp.expect_error('active_trips: a second active trip of one rider',
    $q$INSERT INTO active_trips (rider_id, trip_id, trip_created_at, search_ends_at)
       SELECT rider_id, trip_id, created_at, now() FROM trips WHERE trip_id = current_setting('test.c')::uuid$q$,
    'pk_active_trips');

-- Archiving a month of trips must stay possible: a foreign key from here would forbid it.
DO $$
DECLARE
    month text := (SELECT max(c.relname) FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid WHERE i.inhparent = 'trips'::regclass);
BEGIN
    EXECUTE format('DROP TABLE %I', month);
    PERFORM ensure_monthly_partitions('trips');
END $$;

UPDATE active_trips SET offer_id = uuid_generate_v7(), offer_driver_id = '01940000-0000-7000-8000-000000000202',
                        offer_expires_at = now() + interval '15 seconds'
WHERE trip_id = current_setting('test.a')::uuid;
SELECT pg_temp.expect_error('active_trips: a driver who looks at an offer gets a second one',
    $q$UPDATE active_trips SET offer_id = uuid_generate_v7(), offer_driver_id = '01940000-0000-7000-8000-000000000202',
                               offer_expires_at = now()
       WHERE trip_id = current_setting('test.b')::uuid$q$,
    'uq_active_trips_offer_driver');

SELECT pg_temp.expect_error('active_trips: an offer without an end',
    $q$UPDATE active_trips SET offer_expires_at = NULL WHERE trip_id = current_setting('test.a')::uuid$q$,
    'chk_active_trips_offer_complete');

SELECT pg_temp.expect_error('active_trips: an open offer although a driver has the trip',
    $q$UPDATE active_trips SET driver_id = '01940000-0000-7000-8000-000000000001' WHERE trip_id = current_setting('test.a')::uuid$q$,
    'chk_active_trips_no_offer_with_driver');

UPDATE active_trips SET driver_id = offer_driver_id, offer_driver_id = NULL, offer_expires_at = NULL
WHERE trip_id = current_setting('test.a')::uuid;
SELECT pg_temp.expect_error('active_trips: one driver on two trips',
    $q$UPDATE active_trips SET driver_id = '01940000-0000-7000-8000-000000000202' WHERE trip_id = current_setting('test.b')::uuid$q$,
    'uq_active_trips_driver');

SELECT pg_temp.expect_error('active_trips: a sixth try for the ride PIN',
    $q$UPDATE active_trips SET pin_attempts = 6 WHERE trip_id = current_setting('test.a')::uuid$q$,
    'chk_active_trips_pin');

SELECT pg_temp.expect_true('partial index: the dispatcher''s poll uses idx_active_trips_due',
    position('idx_active_trips_due' IN pg_temp.plan_of(
            $q$SELECT trip_id FROM active_trips WHERE driver_id IS NULL AND next_step_at <= now()
               ORDER BY next_step_at LIMIT 32$q$)) > 0);

\warn ''
\warn '== V4: booking_requests ====================================================='

INSERT INTO booking_requests (rider_id, idempotency_key, request_hash, quote_id, trip_id)
VALUES ('01940000-0000-7000-8000-000000000201', 'one-key-one-key-one-key', repeat('a', 64),
        '01940000-0000-7000-8000-000000000411', current_setting('test.a')::uuid);

SELECT pg_temp.expect_error('booking_requests: the same key of the same rider again',
    $q$INSERT INTO booking_requests (rider_id, idempotency_key, request_hash, quote_id, trip_id)
       VALUES ('01940000-0000-7000-8000-000000000201', 'one-key-one-key-one-key', repeat('a', 64), uuid_generate_v7(), uuid_generate_v7())$q$,
    'pk_booking_requests');

SELECT pg_temp.expect_error('booking_requests: one quote for two bookings',
    $q$INSERT INTO booking_requests (rider_id, idempotency_key, request_hash, quote_id, trip_id)
       VALUES ('01940000-0000-7000-8000-000000000201', 'key-another-456789ab', repeat('a', 64),
               '01940000-0000-7000-8000-000000000411', uuid_generate_v7())$q$,
    'uq_booking_requests_quote');

INSERT INTO booking_requests (rider_id, idempotency_key, request_hash, quote_id, trip_id)
VALUES ('01940000-0000-7000-8000-000000000401', 'one-key-one-key-one-key', repeat('b', 64), uuid_generate_v7(), current_setting('test.b')::uuid);
SELECT pg_temp.expect_true('booking_requests: two riders may choose the same key',
    (SELECT count(*) = 2 FROM booking_requests WHERE idempotency_key = 'one-key-one-key-one-key'));

\warn ''
\warn '== V4: order of the outbox =================================================='

INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, topic, payload, created_at)
VALUES ('TRIP', current_setting('test.a')::uuid, 'First', 'trip.events', '{}', now()),
       ('TRIP', current_setting('test.b')::uuid, 'Other', 'trip.events', '{}', now());
-- Its transaction started earlier but waited for the lock on the trip.
INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, topic, payload, created_at)
VALUES ('TRIP', current_setting('test.a')::uuid, 'Second', 'trip.events', '{}', now() - interval '1 second');

SELECT pg_temp.expect_true('outbox: seq follows the order of the inserts, whatever created_at says',
    (SELECT array_agg(event_type ORDER BY seq) = ARRAY ['First', 'Other', 'Second']::varchar[]
     FROM outbox_events WHERE event_type IN ('First', 'Other', 'Second')));

-- After an hour without Kafka 20,000 events of 5,000 trips wait. The relay takes
-- the first one of each trip and must not read all of them for every batch.
INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, topic, payload)
SELECT 'TRIP', ('01940000-0000-7000-9000-' || lpad((n % 5000)::text, 12, '0'))::uuid, 'Backlog', 'trip.events', '{}'
FROM generate_series(1, 20000) AS n;
ANALYZE outbox_events;
SELECT pg_temp.expect_true('partial indexes: the relay finds the first event of each trip without reading the backlog',
    plan LIKE '%idx_outbox_events_pending_aggregate%' AND plan NOT LIKE '%Hash%' AND plan NOT LIKE '%Sort%')
FROM pg_temp.plan_of($q$SELECT event_id FROM outbox_events e
    WHERE status = 'PENDING' AND next_attempt_at <= now() AND NOT EXISTS (
        SELECT 1 FROM outbox_events p WHERE p.status = 'PENDING' AND p.aggregate_id = e.aggregate_id AND p.seq < e.seq)
    ORDER BY seq LIMIT 500$q$) AS plan;
