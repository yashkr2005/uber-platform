-- =============================================================================
-- V2__init_trips_ledger_outbox.sql
--
--   * trips               : RANGE-partitioned by month on created_at (UTC)
--   * ledger_transactions : one row per money event; holds the idempotency key
--   * ledger_entries      : immutable DEBIT/CREDIT legs; debits = credits per
--                           transaction, enforced by PostgreSQL at COMMIT
--   * outbox_events       : transactional outbox, published to Kafka by a relay
--
-- Retrieval techniques used (and where they are deliberately NOT used):
--   1. Partition pruning      : trips by month, so queries with a time range
--                               only touch the months they need.
--   2. Partial indexes        : active trips, PENDING outbox rows: tiny, RAM-resident.
--   3. Covering index         : ledger account history (append-only table, so
--                               index-only scans really skip the heap). Not on
--                               trips: see the note above idx_trips_rider_history.
--   4. Pre-sorted composites  : (owner, created_at DESC) so history pages need
--                               no SORT step and support keyset pagination.
--
-- Money is always BIGINT in currency minor units (paise / cents), never FLOAT.
-- =============================================================================


-- -----------------------------------------------------------------------------
-- 1. Helpers
-- -----------------------------------------------------------------------------

-- Extract the creation instant embedded in a UUIDv7 (first 48 bits = Unix ms).
-- The app sets trips.created_at from the trip_id it generated, so a caller that
-- only knows the ID can still get partition pruning:
--   WHERE trip_id = $1
--     AND created_at >= uuid_v7_to_timestamptz($1) - interval '1 day'
--     AND created_at <  uuid_v7_to_timestamptz($1) + interval '1 day'
-- Without the range, a lookup by trip_id alone probes every monthly partition.
CREATE OR REPLACE FUNCTION uuid_v7_to_timestamptz(p_id uuid)
    RETURNS timestamptz
    LANGUAGE sql
    IMMUTABLE
    STRICT
    PARALLEL SAFE
AS
$$
SELECT to_timestamp(
               ('x' || encode(substring(uuid_send(p_id) FROM 1 FOR 6), 'hex'))::bit(48)::bigint / 1000.0
       );
$$;

COMMENT ON FUNCTION uuid_v7_to_timestamptz(uuid) IS
    'Returns the millisecond timestamp embedded in a UUIDv7 (for partition pruning by ID).';


-- Create monthly partitions [month(p_from) .. month(p_from) + p_months_ahead]
-- for a table partitioned BY RANGE on a timestamptz column. Idempotent and safe
-- to call concurrently from several app instances. Returns how many it created.
--
-- Called here for the first months, then daily by a scheduled job in
-- core-platform (Day 4+) so there are always 3 months of partitions ahead.
-- Boundaries are UTC month starts with an explicit +00 offset, so the layout
-- never depends on the session's TimeZone setting.
CREATE OR REPLACE FUNCTION ensure_monthly_partitions(
    p_parent       regclass,
    p_from         date DEFAULT (now() AT TIME ZONE 'UTC')::date,
    p_months_ahead integer DEFAULT 3
)
    RETURNS integer
    LANGUAGE plpgsql
AS
$$
DECLARE
    v_schema  text;
    v_table   text;
    v_month   date;
    v_name    text;
    v_created integer := 0;
BEGIN
    IF p_months_ahead < 0 OR p_months_ahead > 24 THEN
        RAISE EXCEPTION 'p_months_ahead must be between 0 and 24, got %', p_months_ahead;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_partitioned_table WHERE partrelid = p_parent) THEN
        RAISE EXCEPTION '% is not a partitioned table', p_parent;
    END IF;

    SELECT n.nspname, c.relname
    INTO v_schema, v_table
    FROM pg_class c
             JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE c.oid = p_parent;

    -- Serialize concurrent callers per parent table (released at commit).
    PERFORM pg_advisory_xact_lock(hashtext('ensure_monthly_partitions:' || p_parent::text));

    -- CREATE TABLE ... PARTITION OF briefly takes a strong lock on the parent.
    -- Fail fast instead of queueing behind a long query and stalling all trip
    -- traffic behind us; the daily job simply tries again tomorrow.
    PERFORM set_config('lock_timeout', '5s', true);

    FOR i IN 0 .. p_months_ahead
        LOOP
            v_month := (date_trunc('month', p_from) + make_interval(months => i))::date;
            v_name := format('%s_%s', v_table, to_char(v_month, 'YYYY_MM'));

            IF to_regclass(format('%I.%I', v_schema, v_name)) IS NULL THEN
                EXECUTE format(
                        'CREATE TABLE %I.%I PARTITION OF %s FOR VALUES FROM (%L) TO (%L)',
                        v_schema, v_name, p_parent,
                        v_month::text || ' 00:00:00+00',
                        (v_month + interval '1 month')::date::text || ' 00:00:00+00'
                        );
                v_created := v_created + 1;
            END IF;
        END LOOP;

    RETURN v_created;
END;
$$;

COMMENT ON FUNCTION ensure_monthly_partitions(regclass, date, integer) IS
    'Idempotently creates UTC-monthly range partitions <table>_YYYY_MM from p_from up to p_months_ahead months ahead.';


-- -----------------------------------------------------------------------------
-- 2. trips (partitioned by month on created_at)
--
-- WHY partition: at 1M+ rides/day one table grows by 30M+ rows a month and its
--      indexes outgrow RAM. Monthly partitions keep the current month's indexes
--      small and hot, and old months can be detached and archived without a
--      giant DELETE.
--
-- PostgreSQL rule: a primary key or unique index on a partitioned table must
--      include the partition key, hence PK (trip_id, created_at). So:
--        - "one active trip per rider" cannot be a database-wide unique index;
--          the dispatch flow enforces it (Redis lock + trip FSM, Days 26-27).
--        - no other table can have a plain FK to trips(trip_id); the ledger
--          and outbox keep trip_id as a value (see below).
--
-- NO DEFAULT PARTITION, on purpose. Rows that land in a default partition make
--      the later CREATE of the matching month fail ("updated partition
--      constraint for default partition would be violated"), so a small miss
--      turns into a stuck one. Instead partitions are kept 3 months ahead and
--      Day 45 alerts when fewer than 2 months remain.
-- -----------------------------------------------------------------------------
CREATE TABLE trips
(
    trip_id             uuid             NOT NULL DEFAULT uuid_generate_v7(),
    -- Partition key. The app sets it to the timestamp inside the trip_id it
    -- generated, so uuid_v7_to_timestamptz(trip_id) = created_at.
    created_at          timestamptz      NOT NULL DEFAULT now(),

    rider_id            uuid             NOT NULL,
    driver_id           uuid,                            -- NULL until a driver accepts

    city_id             varchar(32)      NOT NULL,
    vehicle_tier        varchar(20)      NOT NULL,

    -- Trip state machine. Legal transitions are enforced by the app (Day 27);
    -- the table enforces what data each state must have (constraints below).
    status              varchar(24)      NOT NULL DEFAULT 'REQUESTED',

    -- WGS84 coordinates. DOUBLE PRECISION is right for measurements (not money):
    -- its error is far below GPS accuracy.
    pickup_lat          double precision NOT NULL,
    pickup_lng          double precision NOT NULL,
    drop_lat            double precision NOT NULL,
    drop_lng            double precision NOT NULL,

    -- H3 resolution-8 cell of the pickup (15 lowercase hex chars): surge and
    -- city analytics group by it.
    pickup_h3_index     varchar(15)      NOT NULL,

    -- Money: minor units + ISO 4217 code. No DEFAULT currency: a default would
    -- silently mislabel fares the day a second country launches.
    currency            char(3)          NOT NULL,
    estimated_fare      bigint           NOT NULL,       -- upfront quote shown to the rider
    final_fare          bigint,                          -- required once COMPLETED
    surge_multiplier    numeric(4, 2)    NOT NULL DEFAULT 1.00,

    -- SHA-256 of the HMAC-signed fare quote the rider accepted (Day 20): proof
    -- of what price was agreed, for disputes. Plain SHA-256 is fine here
    -- (unlike phone numbers) because a signed token is long and unguessable.
    -- Replay of one quote for two trips is blocked in Redis on Day 20: a
    -- database-wide UNIQUE is impossible on a partitioned table (see above).
    quote_token_hash    varchar(64)      NOT NULL,

    -- One timestamp per state-machine milestone.
    assigned_at         timestamptz,
    arrived_at          timestamptz,
    started_at          timestamptz,
    completed_at        timestamptz,
    cancelled_at        timestamptz,
    cancelled_by        varchar(10),                     -- RIDER / DRIVER / SYSTEM
    cancellation_reason varchar(64),                     -- e.g. NO_DRIVER_FOUND

    -- Optimistic locking (@Version): two drivers accepting at once, or a
    -- double tap on "Complete" over flaky 4G, update the row only once.
    version             bigint           NOT NULL DEFAULT 0,
    updated_at          timestamptz      NOT NULL DEFAULT now(),

    CONSTRAINT pk_trips PRIMARY KEY (trip_id, created_at),

    -- users / drivers are soft-deleted, never hard-deleted, so RESTRICT is safe.
    CONSTRAINT fk_trips_rider
        FOREIGN KEY (rider_id) REFERENCES users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_trips_driver
        FOREIGN KEY (driver_id) REFERENCES drivers (driver_id) ON DELETE RESTRICT,

    CONSTRAINT chk_trips_status CHECK (status IN (
                                                  'REQUESTED',        -- looking for a driver
                                                  'DRIVER_ASSIGNED',  -- driver accepted, driving to pickup
                                                  'DRIVER_ARRIVED',   -- waiting at pickup
                                                  'IN_PROGRESS',      -- PIN verified, ride started
                                                  'COMPLETED',
                                                  'CANCELLED'
        )),
    CONSTRAINT chk_trips_vehicle_tier
        CHECK (vehicle_tier IN ('AUTO', 'MINI', 'SEDAN', 'XL', 'PREMIER')),
    CONSTRAINT chk_trips_city_id_format
        CHECK (city_id ~ '^[A-Z][A-Z0-9_]{1,31}$'),
    CONSTRAINT chk_trips_coordinates CHECK (
        pickup_lat BETWEEN -90 AND 90 AND pickup_lng BETWEEN -180 AND 180 AND
        drop_lat BETWEEN -90 AND 90 AND drop_lng BETWEEN -180 AND 180),
    CONSTRAINT chk_trips_pickup_h3_format
        CHECK (pickup_h3_index ~ '^[0-9a-f]{15}$'),
    CONSTRAINT chk_trips_currency
        CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_trips_fares
        CHECK (estimated_fare >= 0 AND (final_fare IS NULL OR final_fare >= 0)),
    CONSTRAINT chk_trips_surge
        CHECK (surge_multiplier BETWEEN 1.00 AND 10.00),
    CONSTRAINT chk_trips_quote_token_hash_format
        CHECK (quote_token_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_trips_cancelled_by
        CHECK (cancelled_by IS NULL OR cancelled_by IN ('RIDER', 'DRIVER', 'SYSTEM')),
    CONSTRAINT chk_trips_version
        CHECK (version >= 0),

    -- What each state must carry. A row can never claim a state it has no
    -- data for, whichever service or script wrote it.
    CONSTRAINT chk_trips_driver_required CHECK (
        driver_id IS NOT NULL OR status IN ('REQUESTED', 'CANCELLED')),
    CONSTRAINT chk_trips_assigned_has_ts CHECK (
        status NOT IN ('DRIVER_ASSIGNED', 'DRIVER_ARRIVED', 'IN_PROGRESS', 'COMPLETED') OR assigned_at IS NOT NULL),
    CONSTRAINT chk_trips_started_has_ts CHECK (
        status NOT IN ('IN_PROGRESS', 'COMPLETED') OR started_at IS NOT NULL),
    CONSTRAINT chk_trips_completed_has_data CHECK (
        status <> 'COMPLETED' OR (completed_at IS NOT NULL AND final_fare IS NOT NULL)),
    CONSTRAINT chk_trips_cancelled_has_data CHECK (
        status <> 'CANCELLED' OR (cancelled_at IS NOT NULL AND cancelled_by IS NOT NULL)),
    CONSTRAINT chk_trips_milestone_order CHECK (
        (assigned_at IS NULL OR assigned_at >= created_at) AND
        (started_at IS NULL OR assigned_at IS NULL OR started_at >= assigned_at) AND
        (completed_at IS NULL OR started_at IS NULL OR completed_at >= started_at))
) PARTITION BY RANGE (created_at);

-- Row triggers on a partitioned table are cloned onto every partition.
CREATE TRIGGER trg_trips_set_updated_at
    BEFORE UPDATE ON trips
    FOR EACH ROW
EXECUTE FUNCTION trigger_set_updated_at();

-- Indexes declared on the parent are created on every current and future
-- partition automatically.

-- Rider trip history ("Your trips"), newest first, keyset-paginated:
--   WHERE rider_id = $1 AND created_at < $last_seen ORDER BY created_at DESC LIMIT 20
-- No INCLUDE (covering) columns here on purpose: the screen also needs
-- trip_id, coordinates, fare and currency, so the index could never answer it
-- alone; and in the current month rows change several times per trip, so
-- index-only scans would visit the table anyway. 20 row fetches by index are cheap.
CREATE INDEX idx_trips_rider_history
    ON trips (rider_id, created_at DESC);

-- Driver trip history / earnings screens. Also serves the fk_trips_driver check.
CREATE INDEX idx_trips_driver_history
    ON trips (driver_id, created_at DESC)
    WHERE driver_id IS NOT NULL;

-- "Does this rider / driver already have a live trip?" runs on every booking
-- and every app reconnect (Day 41). Partial: only in-flight trips are indexed,
-- a tiny fraction of all trips; a trip leaves the index when it finishes.
CREATE INDEX idx_trips_active_rider
    ON trips (rider_id)
    WHERE status IN ('REQUESTED', 'DRIVER_ASSIGNED', 'DRIVER_ARRIVED', 'IN_PROGRESS');

CREATE INDEX idx_trips_active_driver
    ON trips (driver_id)
    WHERE status IN ('DRIVER_ASSIGNED', 'DRIVER_ARRIVED', 'IN_PROGRESS');

COMMENT ON TABLE trips IS 'Ride lifecycle. Monthly RANGE partitions on created_at (UTC), named trips_YYYY_MM.';
COMMENT ON COLUMN trips.estimated_fare IS 'Upfront fare in currency minor units (paise/cents).';
COMMENT ON COLUMN trips.final_fare IS 'Charged fare in currency minor units; required when COMPLETED.';
COMMENT ON COLUMN trips.quote_token_hash IS 'SHA-256 (hex) of the signed fare quote the rider accepted.';

-- Current UTC month + 3 months ahead.
SELECT ensure_monthly_partitions('trips');


-- -----------------------------------------------------------------------------
-- 3. Double-entry ledger
--
--   ledger_transactions : one row per money event ("charge trip X").
--   ledger_entries      : its legs. sum(DEBIT) must equal sum(CREDIT).
--
-- Example: a ₹245.00 trip with an 80/20 split (amounts in paise)
--   DEBIT  RIDER            24500
--   CREDIT DRIVER           19600
--   CREDIT PLATFORM_REVENUE  4900      24500 = 19600 + 4900
--
-- WHY a transaction header: the balance rule and the idempotency rule are about
-- the whole money event, not one leg. The header gives both a home:
--   * UNIQUE idempotency_key ('charge_<trip_id>'): Kafka redelivers messages,
--     so the payment consumer may run twice; the second insert fails and the
--     rider is charged once.
--   * a deferred trigger checks debits = credits when the transaction COMMITs.
--
-- Not partitioned: the idempotency key must be unique across all time, which
-- a partitioned table cannot enforce. trip_id is a plain column (no FK)
-- because trips is partitioned and its old months get archived, while ledger
-- rows are kept forever.
--
-- Rows are IMMUTABLE (enforced by triggers below). A mistake is corrected by a
-- new reversing transaction, never by UPDATE or DELETE: that is what makes the
-- ledger auditable.
-- -----------------------------------------------------------------------------
CREATE TABLE ledger_transactions
(
    transaction_id   uuid         NOT NULL DEFAULT uuid_generate_v7(),
    idempotency_key  varchar(128) NOT NULL,
    transaction_type varchar(32)  NOT NULL,
    trip_id          uuid,                               -- NULL for payouts / adjustments
    currency         char(3)      NOT NULL,
    description      varchar(255),
    created_at       timestamptz  NOT NULL DEFAULT now(),

    CONSTRAINT pk_ledger_transactions PRIMARY KEY (transaction_id),
    CONSTRAINT uq_ledger_transactions_idempotency_key UNIQUE (idempotency_key),
    -- Target of the composite FK that forces every leg into the same currency.
    CONSTRAINT uq_ledger_transactions_id_currency UNIQUE (transaction_id, currency),

    CONSTRAINT chk_ledger_transactions_type CHECK (transaction_type IN (
                                                                        'TRIP_CHARGE', 'TRIP_REFUND',
                                                                        'DRIVER_PAYOUT', 'ADJUSTMENT')),
    CONSTRAINT chk_ledger_transactions_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_ledger_transactions_idempotency_key CHECK (length(btrim(idempotency_key)) > 0)
);

-- Receipts and disputes: every money event of one trip.
CREATE INDEX idx_ledger_transactions_trip
    ON ledger_transactions (trip_id)
    WHERE trip_id IS NOT NULL;

CREATE TABLE ledger_entries
(
    entry_id           uuid        NOT NULL DEFAULT uuid_generate_v7(),
    transaction_id     uuid        NOT NULL,

    -- Whose money: a typed account instead of a string like 'RIDER:<uuid>', so
    -- the owner is a real FK and statements can be indexed.
    account_type       varchar(32) NOT NULL,
    account_owner_id   uuid,                             -- users.id; NULL for platform accounts

    direction          varchar(6)  NOT NULL,
    amount_minor_units bigint      NOT NULL,             -- always > 0; direction gives the sign
    currency           char(3)     NOT NULL,
    created_at         timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT pk_ledger_entries PRIMARY KEY (entry_id),

    -- A leg can only exist in its transaction's currency, so "debit INR,
    -- credit USD" can never balance by accident.
    CONSTRAINT fk_ledger_entries_transaction
        FOREIGN KEY (transaction_id, currency)
            REFERENCES ledger_transactions (transaction_id, currency) ON DELETE RESTRICT,
    CONSTRAINT fk_ledger_entries_owner
        FOREIGN KEY (account_owner_id) REFERENCES users (id) ON DELETE RESTRICT,

    CONSTRAINT chk_ledger_entries_account_type CHECK (account_type IN (
                                                                       'RIDER', 'DRIVER', 'PLATFORM_REVENUE',
                                                                       'PAYMENT_GATEWAY_CLEARING', 'TAX_PAYABLE')),
    CONSTRAINT chk_ledger_entries_owner CHECK (
        (account_type IN ('RIDER', 'DRIVER')) = (account_owner_id IS NOT NULL)),
    CONSTRAINT chk_ledger_entries_direction CHECK (direction IN ('DEBIT', 'CREDIT')),
    CONSTRAINT chk_ledger_entries_amount CHECK (amount_minor_units > 0)
);

-- Legs of one transaction: used by the balance check and the FK.
CREATE INDEX idx_ledger_entries_transaction
    ON ledger_entries (transaction_id);

-- COVERING INDEX for wallet / earnings history, newest first:
--   SELECT transaction_id, direction, amount_minor_units, currency, created_at
--   FROM ledger_entries
--   WHERE account_type = 'DRIVER' AND account_owner_id = $1
--   ORDER BY created_at DESC LIMIT 50;
-- Every column the query reads is in the index, and the table is append-only
-- (vacuum marks its pages all-visible), so PostgreSQL answers with an
-- Index-Only Scan and never reads the table itself.
CREATE INDEX idx_ledger_entries_account_history
    ON ledger_entries (account_type, account_owner_id, created_at DESC)
    INCLUDE (transaction_id, direction, amount_minor_units, currency);


-- 3a. Balance rule, checked at COMMIT (DEFERRABLE INITIALLY DEFERRED): the app
--     inserts the header and all legs first; the check runs once all are in.
--     It also fires for the header, which catches a header with no legs.
CREATE OR REPLACE FUNCTION ledger_assert_balanced()
    RETURNS trigger
    LANGUAGE plpgsql
AS
$$
DECLARE
    v_debits  bigint;
    v_credits bigint;
    v_entries integer;
BEGIN
    SELECT coalesce(sum(amount_minor_units) FILTER (WHERE direction = 'DEBIT'), 0),
           coalesce(sum(amount_minor_units) FILTER (WHERE direction = 'CREDIT'), 0),
           count(*)
    INTO v_debits, v_credits, v_entries
    FROM ledger_entries
    WHERE transaction_id = NEW.transaction_id;

    IF v_entries < 2 OR v_debits <> v_credits THEN
        RAISE EXCEPTION 'ledger transaction % is unbalanced (entries=%, debits=%, credits=%)',
            NEW.transaction_id, v_entries, v_debits, v_credits
            USING ERRCODE = 'check_violation',
                  CONSTRAINT = 'chk_ledger_transaction_balanced';
    END IF;

    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER trg_ledger_entries_balanced
    AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
EXECUTE FUNCTION ledger_assert_balanced();

CREATE CONSTRAINT TRIGGER trg_ledger_transactions_balanced
    AFTER INSERT ON ledger_transactions
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
EXECUTE FUNCTION ledger_assert_balanced();


-- 3b. Immutability: UPDATE, DELETE and TRUNCATE are refused for everyone,
--     including the table owner and ad-hoc ops sessions.
CREATE OR REPLACE FUNCTION ledger_reject_mutation()
    RETURNS trigger
    LANGUAGE plpgsql
AS
$$
BEGIN
    RAISE EXCEPTION '% is append-only: % is not allowed; post a reversing transaction instead',
        TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'insufficient_privilege';
END;
$$;

CREATE TRIGGER trg_ledger_transactions_immutable
    BEFORE UPDATE OR DELETE ON ledger_transactions
    FOR EACH ROW
EXECUTE FUNCTION ledger_reject_mutation();

CREATE TRIGGER trg_ledger_transactions_no_truncate
    BEFORE TRUNCATE ON ledger_transactions
    FOR EACH STATEMENT
EXECUTE FUNCTION ledger_reject_mutation();

CREATE TRIGGER trg_ledger_entries_immutable
    BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW
EXECUTE FUNCTION ledger_reject_mutation();

CREATE TRIGGER trg_ledger_entries_no_truncate
    BEFORE TRUNCATE ON ledger_entries
    FOR EACH STATEMENT
EXECUTE FUNCTION ledger_reject_mutation();

COMMENT ON TABLE ledger_transactions IS 'Double-entry journal header: one per money event, globally idempotent.';
COMMENT ON TABLE ledger_entries IS 'Immutable DEBIT/CREDIT legs; sum(DEBIT) = sum(CREDIT) per transaction, enforced at COMMIT.';
COMMENT ON COLUMN ledger_entries.amount_minor_units IS 'Positive amount in currency minor units; sign is given by direction.';


-- -----------------------------------------------------------------------------
-- 4. outbox_events (Transactional Outbox)
--
-- WHY: "UPDATE trips ...; COMMIT; then kafka.send(...)" loses the event if the
--      pod dies between the two steps, and the rider is never charged. Instead
--      the event row is INSERTed in the SAME transaction as the trip change:
--      both commit or neither does. A relay (Day 28) then publishes PENDING
--      rows to Kafka and marks them PUBLISHED.
--      Delivery is at-least-once, so consumers dedupe on event_id.
--
-- Retention: the relay deletes PUBLISHED rows older than 7 days in small
--      batches. event_id is a UUIDv7, so "older than 7 days" is a primary-key
--      range scan and needs no extra index.
-- -----------------------------------------------------------------------------
CREATE TABLE outbox_events
(
    event_id        uuid         NOT NULL DEFAULT uuid_generate_v7(),

    aggregate_type  varchar(64)  NOT NULL,     -- e.g. 'TRIP'
    -- Kafka record key: all events of one trip go to one partition, in order.
    aggregate_id    uuid         NOT NULL,
    event_type      varchar(64)  NOT NULL,     -- e.g. 'TripCompleted'
    topic           varchar(249) NOT NULL,     -- Kafka's max topic-name length

    payload         jsonb        NOT NULL,
    -- Copied into Kafka headers: W3C traceparent (Day 36), schema version, etc.
    headers         jsonb        NOT NULL DEFAULT '{}'::jsonb,

    status          varchar(16)  NOT NULL DEFAULT 'PENDING',
    retry_count     integer      NOT NULL DEFAULT 0,
    next_attempt_at timestamptz  NOT NULL DEFAULT now(),   -- exponential backoff
    last_error      varchar(2000),

    created_at      timestamptz  NOT NULL DEFAULT now(),
    published_at    timestamptz,

    CONSTRAINT pk_outbox_events PRIMARY KEY (event_id),

    CONSTRAINT chk_outbox_events_status CHECK (status IN ('PENDING', 'PUBLISHED', 'FAILED')),
    CONSTRAINT chk_outbox_events_topic CHECK (topic ~ '^[A-Za-z0-9._-]+$'),
    CONSTRAINT chk_outbox_events_payload_object CHECK (jsonb_typeof(payload) = 'object'),
    CONSTRAINT chk_outbox_events_headers_object CHECK (jsonb_typeof(headers) = 'object'),
    CONSTRAINT chk_outbox_events_retry_count CHECK (retry_count >= 0),
    CONSTRAINT chk_outbox_events_published_ts CHECK ((status = 'PUBLISHED') = (published_at IS NOT NULL))
);

-- The relay polls every ~100 ms:
--   SELECT ... FROM outbox_events
--   WHERE status = 'PENDING' AND next_attempt_at <= now()
--   ORDER BY created_at LIMIT 500
--   FOR UPDATE SKIP LOCKED;
-- PARTIAL INDEX: only unpublished rows are in it, so it stays a handful of
-- entries however many millions of events have been published.
CREATE INDEX idx_outbox_events_pending
    ON outbox_events (created_at)
    WHERE status = 'PENDING';

COMMENT ON TABLE outbox_events IS 'Transactional outbox: written with the business change, published to Kafka by the relay.';
COMMENT ON COLUMN outbox_events.aggregate_id IS 'Kafka record key, so events of one entity stay in order.';
