-- =============================================================================
-- V2 guardrail tests: partitions, trips, double-entry ledger, outbox.
-- Each test prints "PASS ..." or raises "FAIL ..." (non-zero exit).
-- Fixtures use their own IDs (...02xx / ...03xx), independent of the V1 tests.
-- =============================================================================

-- Returns the plan text of p_sql, with seq scans and bitmap scans switched off
-- so the planner shows which index it would use on a big table (the test
-- tables are tiny, where a seq scan would always win).
CREATE FUNCTION pg_temp.plan_of(p_sql text)
    RETURNS text
    LANGUAGE plpgsql
AS
$$
DECLARE
    v_plan text := '';
    v_line text;
BEGIN
    PERFORM set_config('enable_seqscan', 'off', true);
    PERFORM set_config('enable_bitmapscan', 'off', true);
    FOR v_line IN EXECUTE 'EXPLAIN ' || p_sql
        LOOP
            v_plan := v_plan || v_line || E'\n';
        END LOOP;
    PERFORM set_config('enable_seqscan', 'on', true);
    PERFORM set_config('enable_bitmapscan', 'on', true);
    RETURN v_plan;
END;
$$;

-- Number of distinct trips_YYYY_MM partitions a plan touches.
CREATE FUNCTION pg_temp.partitions_in(p_plan text)
    RETURNS bigint
    LANGUAGE sql
AS
$$
SELECT count(DISTINCT m[1]) FROM regexp_matches(p_plan, '(trips_\d{4}_\d{2})', 'g') AS m;
$$;

\warn ''
\warn '== V2: partitions ==========================================================='

SELECT pg_temp.expect_true('partitions: trips has the current UTC month + 3 ahead',
    (SELECT count(*) = 4 FROM pg_inherits WHERE inhparent = 'trips'::regclass)
    AND to_regclass('trips_' || to_char(now() AT TIME ZONE 'UTC', 'YYYY_MM')) IS NOT NULL);

SELECT pg_temp.expect_true('partitions: no DEFAULT partition',
    (SELECT partdefid = 0 FROM pg_partitioned_table WHERE partrelid = 'trips'::regclass));

SELECT pg_temp.expect_true('partitions: ensure_monthly_partitions is idempotent',
    ensure_monthly_partitions('trips') = 0);

SELECT pg_temp.expect_true('partitions: extending the horizon creates just the missing month',
    ensure_monthly_partitions('trips', p_months_ahead => 4) = 1);

SELECT pg_temp.expect_true('partitions: every partition got the PK + 3 indexes (V10 has dropped one) and the trigger',
    (SELECT bool_and(
                    (SELECT count(*) FROM pg_index x WHERE x.indrelid = i.inhrelid) = 4
                AND (SELECT count(*) FROM pg_trigger t
                     WHERE t.tgrelid = i.inhrelid AND t.tgname = 'trg_trips_set_updated_at') = 1)
     FROM pg_inherits i WHERE i.inhparent = 'trips'::regclass));

SELECT pg_temp.expect_true('helpers: uuid_v7_to_timestamptz reads the time inside a UUIDv7',
    abs(extract(epoch FROM uuid_v7_to_timestamptz(uuid_generate_v7()) - clock_timestamp())) < 1);

\warn ''
\warn '== V2: trips ================================================================'

-- Fixtures: one rider, one KYC-approved driver.
INSERT INTO users (id, role, phone_hash, phone_encrypted, full_name, password_hash, city_id)
VALUES ('01940000-0000-7000-8000-000000000201', 'RIDER', repeat('7', 64), decode(repeat('ab', 40), 'hex'),
        'Ananya Rao', 'h', 'BLR'),
       ('01940000-0000-7000-8000-000000000202', 'DRIVER', repeat('8', 64), decode(repeat('ab', 40), 'hex'),
        'Imran Khan', 'h', 'BLR');
INSERT INTO drivers (driver_id, city_id, kyc_status, vehicle_tier, vehicle_plate, vehicle_model, license_number_hash)
VALUES ('01940000-0000-7000-8000-000000000202', 'BLR', 'APPROVED', 'MINI', 'KA02CD5678', 'WagonR', repeat('9', 64));

-- The app generates trip_id (UUIDv7) and sets created_at to the time inside it.
SELECT set_config('test.trip', uuid_generate_v7()::text, true);

INSERT INTO trips (trip_id, created_at, rider_id, city_id, vehicle_tier,
                   pickup_lat, pickup_lng, drop_lat, drop_lng, pickup_h3_index,
                   currency, estimated_fare, quote_token_hash)
VALUES (current_setting('test.trip')::uuid, uuid_v7_to_timestamptz(current_setting('test.trip')::uuid),
        '01940000-0000-7000-8000-000000000201', 'BLR', 'MINI',
        12.9716, 77.5946, 12.9352, 77.6245, '8860145b49fffff',
        'INR', 24500, repeat('c', 64));

SELECT pg_temp.expect_true('trips: row is routed into this month''s partition automatically',
    (SELECT tableoid::regclass::text = 'trips_' || to_char(now() AT TIME ZONE 'UTC', 'YYYY_MM')
     FROM trips WHERE trip_id = current_setting('test.trip')::uuid));

-- Full happy path through the state machine (clock_timestamp() = real time,
-- so each milestone is later than the previous one).
UPDATE trips SET status = 'DRIVER_ASSIGNED', driver_id = '01940000-0000-7000-8000-000000000202',
                 assigned_at = clock_timestamp()
WHERE trip_id = current_setting('test.trip')::uuid;
UPDATE trips SET status = 'DRIVER_ARRIVED', arrived_at = clock_timestamp()
WHERE trip_id = current_setting('test.trip')::uuid;
UPDATE trips SET status = 'IN_PROGRESS', started_at = clock_timestamp()
WHERE trip_id = current_setting('test.trip')::uuid;
UPDATE trips SET status = 'COMPLETED', completed_at = clock_timestamp(), final_fare = 26100
WHERE trip_id = current_setting('test.trip')::uuid;

SELECT pg_temp.expect_true('trips: REQUESTED -> ASSIGNED -> ARRIVED -> IN_PROGRESS -> COMPLETED accepted',
    (SELECT status = 'COMPLETED' AND final_fare = 26100
     FROM trips WHERE trip_id = current_setting('test.trip')::uuid));

-- A second, still-REQUESTED trip to try illegal states on.
SELECT set_config('test.trip2', uuid_generate_v7()::text, true);
INSERT INTO trips (trip_id, created_at, rider_id, city_id, vehicle_tier,
                   pickup_lat, pickup_lng, drop_lat, drop_lng, pickup_h3_index,
                   currency, estimated_fare, quote_token_hash)
VALUES (current_setting('test.trip2')::uuid, uuid_v7_to_timestamptz(current_setting('test.trip2')::uuid),
        '01940000-0000-7000-8000-000000000201', 'BLR', 'MINI',
        12.9716, 77.5946, 12.9352, 77.6245, '8860145b49fffff',
        'INR', 18000, repeat('d', 64));

SELECT pg_temp.expect_error('trips: DRIVER_ASSIGNED with no driver',
    $q$UPDATE trips SET status = 'DRIVER_ASSIGNED', assigned_at = clock_timestamp()
       WHERE trip_id = current_setting('test.trip2')::uuid$q$,
    'chk_trips_driver_required');

SELECT pg_temp.expect_error('trips: COMPLETED without a final fare',
    $q$UPDATE trips SET status = 'COMPLETED', driver_id = '01940000-0000-7000-8000-000000000202',
                        assigned_at = clock_timestamp(), started_at = clock_timestamp(),
                        completed_at = clock_timestamp()
       WHERE trip_id = current_setting('test.trip2')::uuid$q$,
    'chk_trips_completed_has_data');

SELECT pg_temp.expect_error('trips: CANCELLED without saying who cancelled',
    $q$UPDATE trips SET status = 'CANCELLED', cancelled_at = clock_timestamp()
       WHERE trip_id = current_setting('test.trip2')::uuid$q$,
    'chk_trips_cancelled_has_data');

SELECT pg_temp.expect_error('trips: surge below 1.0x',
    $q$UPDATE trips SET surge_multiplier = 0.50 WHERE trip_id = current_setting('test.trip2')::uuid$q$,
    'chk_trips_surge');

SELECT pg_temp.expect_error('trips: latitude out of range',
    $q$UPDATE trips SET pickup_lat = 129.7 WHERE trip_id = current_setting('test.trip2')::uuid$q$,
    'chk_trips_coordinates');

SELECT pg_temp.expect_error('trips: quote token stored raw instead of as a SHA-256 hash',
    $q$UPDATE trips SET quote_token_hash = 'quote_hash_1' WHERE trip_id = current_setting('test.trip2')::uuid$q$,
    'chk_trips_quote_token_hash_format');

SELECT pg_temp.expect_error('trips: rider that does not exist',
    $q$UPDATE trips SET rider_id = '01940000-0000-7000-8000-0000000009ff'
       WHERE trip_id = current_setting('test.trip2')::uuid$q$,
    'fk_trips_rider');

SELECT pg_temp.expect_error('trips: a month with no partition fails loudly (no silent default)',
    $q$INSERT INTO trips (rider_id, city_id, vehicle_tier, pickup_lat, pickup_lng, drop_lat, drop_lng,
                          pickup_h3_index, currency, estimated_fare, quote_token_hash, created_at)
       VALUES ('01940000-0000-7000-8000-000000000201', 'BLR', 'MINI', 12.9, 77.5, 12.9, 77.6,
               '8860145b49fffff', 'INR', 100, repeat('e', 64), '2035-01-01 00:00:00+00')$q$,
    'no partition of relation');

\warn ''
\warn '== V2: retrieval plans (EXPLAIN) ============================================'

-- 1. Partition pruning: a one-month range touches exactly one partition.
DO
$$
    DECLARE
        v_from timestamptz := date_trunc('month', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC';
        v_to   timestamptz := (date_trunc('month', now() AT TIME ZONE 'UTC') + interval '1 month') AT TIME ZONE 'UTC';
    BEGIN
        PERFORM pg_temp.expect_true('pruning: a one-month query scans only that month''s partition',
            pg_temp.partitions_in(pg_temp.plan_of(format(
                    'SELECT * FROM trips WHERE created_at >= %L AND created_at < %L', v_from, v_to))) = 1);
    END
$$;

-- 1b. Lookup by trip_id: without a time range every partition is probed; with
--     the range derived from the UUIDv7 it is one partition (two at a month edge).
DO
$$
    DECLARE
        v_id    uuid := current_setting('test.trip')::uuid;
        v_parts bigint := (SELECT count(*) FROM pg_inherits WHERE inhparent = 'trips'::regclass);
    BEGIN
        PERFORM pg_temp.expect_true('pruning: lookup by trip_id alone probes every partition',
            pg_temp.partitions_in(pg_temp.plan_of(format(
                    'SELECT * FROM trips WHERE trip_id = %L', v_id))) = v_parts);
        PERFORM pg_temp.expect_true('pruning: trip_id + range from uuid_v7_to_timestamptz() probes 1-2 partitions',
            pg_temp.partitions_in(pg_temp.plan_of(format(
                    'SELECT * FROM trips WHERE trip_id = %1$L
                       AND created_at >= uuid_v7_to_timestamptz(%1$L) - interval ''1 day''
                       AND created_at <  uuid_v7_to_timestamptz(%1$L) + interval ''1 day''', v_id))) <= 2);
    END
$$;

-- 2. Pre-sorted composite index: newest-first history needs no Sort step.
SELECT pg_temp.expect_true('pre-sorted index: rider history ORDER BY created_at DESC has no Sort node',
    position('Sort  (cost' IN pg_temp.plan_of(
            $q$SELECT trip_id, created_at, status FROM trips
               WHERE rider_id = '01940000-0000-7000-8000-000000000201'
               ORDER BY created_at DESC LIMIT 20$q$)) = 0);

-- 3. Covering index: wallet history is answered from the index alone.
SELECT pg_temp.expect_true('covering index: driver wallet history is an Index Only Scan',
    position('Index Only Scan using idx_ledger_entries_account_history' IN pg_temp.plan_of(
            $q$SELECT transaction_id, direction, amount_minor_units, currency, created_at
               FROM ledger_entries
               WHERE account_type = 'DRIVER' AND account_owner_id = '01940000-0000-7000-8000-000000000202'
               ORDER BY created_at DESC LIMIT 50$q$)) > 0);

-- 4. Partial index: the outbox relay's poll uses the PENDING-only index.
SELECT pg_temp.expect_true('partial index: outbox relay poll uses idx_outbox_events_pending',
    position('idx_outbox_events_pending' IN pg_temp.plan_of(
            $q$SELECT event_id FROM outbox_events
               WHERE status = 'PENDING' AND next_attempt_at <= now()
               ORDER BY seq LIMIT 500$q$)) > 0);

\warn ''
\warn '== V2: double-entry ledger =================================================='

-- Balanced ₹261.00 charge, 80/20 split, checked immediately.
INSERT INTO ledger_transactions (transaction_id, idempotency_key, transaction_type, trip_id, currency)
VALUES ('01940000-0000-7000-8000-000000000301', 'charge_' || current_setting('test.trip'),
        'TRIP_CHARGE', current_setting('test.trip')::uuid, 'INR');
INSERT INTO ledger_entries (transaction_id, account_type, account_owner_id, direction, amount_minor_units, currency)
VALUES ('01940000-0000-7000-8000-000000000301', 'RIDER', '01940000-0000-7000-8000-000000000201', 'DEBIT', 26100, 'INR'),
       ('01940000-0000-7000-8000-000000000301', 'DRIVER', '01940000-0000-7000-8000-000000000202', 'CREDIT', 20880, 'INR'),
       ('01940000-0000-7000-8000-000000000301', 'PLATFORM_REVENUE', NULL, 'CREDIT', 5220, 'INR');
SET CONSTRAINTS ALL IMMEDIATE;   -- run the deferred balance check now instead of at COMMIT
SET CONSTRAINTS ALL DEFERRED;
SELECT pg_temp.expect_true('ledger: balanced 3-leg charge accepted (26100 = 20880 + 5220)', true);

SELECT pg_temp.expect_error('ledger: Kafka redelivers trip.completed -> second charge rejected',
    $q$INSERT INTO ledger_transactions (idempotency_key, transaction_type, trip_id, currency)
       VALUES ('charge_' || current_setting('test.trip'), 'TRIP_CHARGE', current_setting('test.trip')::uuid, 'INR')$q$,
    'uq_ledger_transactions_idempotency_key');

SELECT pg_temp.expect_error('ledger: unbalanced transaction rejected at commit',
    $q$INSERT INTO ledger_transactions (transaction_id, idempotency_key, transaction_type, currency)
         VALUES ('01940000-0000-7000-8000-000000000302', 'adj_unbalanced', 'ADJUSTMENT', 'INR');
       INSERT INTO ledger_entries (transaction_id, account_type, direction, amount_minor_units, currency)
         VALUES ('01940000-0000-7000-8000-000000000302', 'PLATFORM_REVENUE', 'DEBIT', 1000, 'INR'),
                ('01940000-0000-7000-8000-000000000302', 'TAX_PAYABLE', 'CREDIT', 999, 'INR');
       SET CONSTRAINTS ALL IMMEDIATE$q$,
    'chk_ledger_transaction_balanced');
SET CONSTRAINTS ALL DEFERRED;

SELECT pg_temp.expect_error('ledger: transaction header with no legs rejected at commit',
    $q$INSERT INTO ledger_transactions (idempotency_key, transaction_type, currency)
         VALUES ('adj_empty', 'ADJUSTMENT', 'INR');
       SET CONSTRAINTS ALL IMMEDIATE$q$,
    'chk_ledger_transaction_balanced');
SET CONSTRAINTS ALL DEFERRED;

SELECT pg_temp.expect_error('ledger: leg in a different currency from its transaction',
    $q$INSERT INTO ledger_entries (transaction_id, account_type, direction, amount_minor_units, currency)
       VALUES ('01940000-0000-7000-8000-000000000301', 'PLATFORM_REVENUE', 'DEBIT', 1, 'USD')$q$,
    'fk_ledger_entries_transaction');

SELECT pg_temp.expect_error('ledger: negative amount',
    $q$INSERT INTO ledger_entries (transaction_id, account_type, direction, amount_minor_units, currency)
       VALUES ('01940000-0000-7000-8000-000000000301', 'PLATFORM_REVENUE', 'DEBIT', -5, 'INR')$q$,
    'chk_ledger_entries_amount');

SELECT pg_temp.expect_error('ledger: RIDER account without an owner',
    $q$INSERT INTO ledger_entries (transaction_id, account_type, direction, amount_minor_units, currency)
       VALUES ('01940000-0000-7000-8000-000000000301', 'RIDER', 'DEBIT', 5, 'INR')$q$,
    'chk_ledger_entries_owner');

SELECT pg_temp.expect_error('ledger: UPDATE of a posted leg',
    $q$UPDATE ledger_entries SET amount_minor_units = 1 WHERE direction = 'DEBIT'$q$,
    'append-only');

SELECT pg_temp.expect_error('ledger: DELETE of a transaction',
    $q$DELETE FROM ledger_transactions$q$,
    'append-only');

SELECT pg_temp.expect_error('ledger: TRUNCATE',
    $q$TRUNCATE ledger_entries$q$,
    'append-only');

-- Corrections are new, reversing transactions.
INSERT INTO ledger_transactions (transaction_id, idempotency_key, transaction_type, trip_id, currency)
VALUES ('01940000-0000-7000-8000-000000000303', 'refund_' || current_setting('test.trip'),
        'TRIP_REFUND', current_setting('test.trip')::uuid, 'INR');
INSERT INTO ledger_entries (transaction_id, account_type, account_owner_id, direction, amount_minor_units, currency)
VALUES ('01940000-0000-7000-8000-000000000303', 'PLATFORM_REVENUE', NULL, 'DEBIT', 5220, 'INR'),
       ('01940000-0000-7000-8000-000000000303', 'DRIVER', '01940000-0000-7000-8000-000000000202', 'DEBIT', 20880, 'INR'),
       ('01940000-0000-7000-8000-000000000303', 'RIDER', '01940000-0000-7000-8000-000000000201', 'CREDIT', 26100, 'INR');
SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;
SELECT pg_temp.expect_true('ledger: a refund is a new reversing transaction; rider nets to zero',
    (SELECT sum(CASE direction WHEN 'DEBIT' THEN amount_minor_units ELSE -amount_minor_units END) = 0
     FROM ledger_entries WHERE account_type = 'RIDER'
                           AND account_owner_id = '01940000-0000-7000-8000-000000000201'));

\warn ''
\warn '== V2: outbox_events ========================================================'

-- In the app this INSERT sits in the same transaction as the trip UPDATE.
INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, topic, payload, headers)
VALUES ('TRIP', current_setting('test.trip')::uuid, 'TripCompleted', 'trip.events',
        jsonb_build_object('trip_id', current_setting('test.trip'), 'status', 'COMPLETED', 'final_fare', 26100),
        '{"traceparent":"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"}');

SELECT pg_temp.expect_true('outbox: event stored as PENDING with retry_count 0',
    (SELECT status = 'PENDING' AND retry_count = 0 FROM outbox_events
     WHERE aggregate_id = current_setting('test.trip')::uuid));

SELECT pg_temp.expect_error('outbox: PUBLISHED without published_at',
    $q$UPDATE outbox_events SET status = 'PUBLISHED'$q$,
    'chk_outbox_events_published_ts');

SELECT pg_temp.expect_error('outbox: payload that is not a JSON object',
    $q$INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, topic, payload)
       VALUES ('TRIP', uuid_generate_v7(), 'X', 'trip.events', '[1,2,3]')$q$,
    'chk_outbox_events_payload_object');

SELECT pg_temp.expect_error('outbox: topic name Kafka would refuse',
    $q$INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, topic, payload)
       VALUES ('TRIP', uuid_generate_v7(), 'X', 'trip events!', '{}')$q$,
    'chk_outbox_events_topic');

UPDATE outbox_events SET status = 'PUBLISHED', published_at = clock_timestamp()
WHERE aggregate_id = current_setting('test.trip')::uuid;
SELECT pg_temp.expect_true('outbox: relay marks the event PUBLISHED',
    (SELECT status = 'PUBLISHED' FROM outbox_events WHERE aggregate_id = current_setting('test.trip')::uuid));
