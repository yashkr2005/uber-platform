-- =============================================================================
-- V4: booking and dispatch.
--
--   1. active_trips     : one row per trip that has not ended. Its unique columns
--                         make "one trip per rider, one per driver" a rule of the
--                         database, whatever happens to the locks in Redis.
--   2. booking_requests : a booking that is sent twice creates one trip, and a
--                         quote is good for one booking.
--   3. tracking_stops   : drivers whose live position must stop reaching a rider.
--   4. outbox_events    : seq, the order in which events are published.
--   5. leases           : which pod does a job that only one may do at a time.
--
-- The new column rewrites outbox_events. That is fine here: until this version
-- nothing wrote to it, so the table is empty.
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. active_trips
--
-- WHY a table of its own: trips is partitioned by month, and a unique index on a
--      partitioned table must contain the partition key. So "at most one active
--      trip per rider" cannot be a rule of trips. Here it can.
--
-- Every change of a trip first locks its row here (SELECT ... FOR UPDATE), so two
-- people who change one trip at the same moment come one after the other. The row
-- is deleted in the transaction that ends the trip: the table stays as small as
-- the number of rides going on right now.
-- -----------------------------------------------------------------------------
CREATE TABLE active_trips
(
    rider_id           uuid        NOT NULL,
    -- No foreign key: it would forbid to drop the months of trips that are archived
    -- (V2). Both rows are written in one transaction, and trips are never deleted.
    trip_id            uuid        NOT NULL,
    trip_created_at    timestamptz NOT NULL,        -- the other half of the key of trips
    driver_id          uuid,                        -- NULL while a driver is searched

    -- The search. next_step_at is when somebody has to look at this trip again; a
    -- pod that takes it moves it a few seconds ahead. If the pod dies, the trip is
    -- due again by itself.
    next_step_at       timestamptz NOT NULL DEFAULT now(),
    search_ends_at     timestamptz NOT NULL,
    asked_driver_ids   uuid[]      NOT NULL DEFAULT '{}',   -- declined or did not answer

    -- The offer a driver is looking at. offer_id stays after they accepted, so that
    -- a repeated tap on "Accept" can be recognised.
    offer_id           uuid,
    offer_driver_id    uuid,
    offer_expires_at   timestamptz,
    pickup_eta_seconds integer,                     -- of the driver asked last

    -- The ride PIN is calculated from the trip and pin_version, never stored.
    pin_version        integer     NOT NULL DEFAULT 1,
    pin_attempts       integer     NOT NULL DEFAULT 0,

    CONSTRAINT pk_active_trips PRIMARY KEY (rider_id),
    CONSTRAINT uq_active_trips_trip UNIQUE (trip_id),
    CONSTRAINT uq_active_trips_driver UNIQUE (driver_id),
    CONSTRAINT uq_active_trips_offer UNIQUE (offer_id),
    -- A driver looks at one offer at a time.
    CONSTRAINT uq_active_trips_offer_driver UNIQUE (offer_driver_id),

    CONSTRAINT fk_active_trips_driver
        FOREIGN KEY (driver_id) REFERENCES drivers (driver_id),
    CONSTRAINT fk_active_trips_offer_driver
        FOREIGN KEY (offer_driver_id) REFERENCES drivers (driver_id),

    CONSTRAINT chk_active_trips_offer_complete CHECK (
        (offer_driver_id IS NULL) = (offer_expires_at IS NULL)
            AND (offer_driver_id IS NULL OR offer_id IS NOT NULL)),
    CONSTRAINT chk_active_trips_no_offer_with_driver
        CHECK (driver_id IS NULL OR offer_driver_id IS NULL),
    CONSTRAINT chk_active_trips_eta CHECK (pickup_eta_seconds >= 0),
    CONSTRAINT chk_active_trips_pin CHECK (pin_version >= 1 AND pin_attempts BETWEEN 0 AND 5)
) WITH (
    -- Few rows that change and go all the time: clean up after 1,000 dead ones.
    autovacuum_vacuum_scale_factor = 0, autovacuum_vacuum_threshold = 1000);

-- "Which trips need a look now?", asked several times a second.
CREATE INDEX idx_active_trips_due
    ON active_trips (next_step_at)
    WHERE driver_id IS NULL;

COMMENT ON TABLE active_trips IS 'Trips that have not ended: at most one per rider and per driver. Locked before every change of a trip.';


-- -----------------------------------------------------------------------------
-- 2. booking_requests
--
-- The app sends an Idempotency-Key with a booking and the same one when it tries
-- again. Rows are deleted after two days. quote_id is a UUIDv7, so its index also
-- finds the old rows.
-- -----------------------------------------------------------------------------
CREATE TABLE booking_requests
(
    rider_id        uuid        NOT NULL,
    idempotency_key varchar(64) NOT NULL,
    request_hash    varchar(64) NOT NULL,       -- SHA-256: the same key with another content is a mistake
    quote_id        uuid        NOT NULL,
    trip_id         uuid        NOT NULL,

    CONSTRAINT pk_booking_requests PRIMARY KEY (rider_id, idempotency_key),
    CONSTRAINT uq_booking_requests_quote UNIQUE (quote_id),
    CONSTRAINT chk_booking_requests_key CHECK (idempotency_key ~ '^[A-Za-z0-9_-]{16,64}$'),
    CONSTRAINT chk_booking_requests_hash CHECK (request_hash ~ '^[0-9a-f]{64}$')
);

COMMENT ON TABLE booking_requests IS 'Which trip a booking request created: a repeated request gets the same trip. Kept for two days.';


-- -----------------------------------------------------------------------------
-- 3. tracking_stops
--
-- Written in the transaction that ends a trip, deleted once a gateway confirmed
-- the stop. Otherwise a gateway that is restarted at the wrong moment would let
-- a rider follow the driver for up to six hours after the trip.
-- -----------------------------------------------------------------------------
CREATE TABLE tracking_stops
(
    trip_id    uuid        NOT NULL,
    driver_id  uuid        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT pk_tracking_stops PRIMARY KEY (trip_id)
);


-- -----------------------------------------------------------------------------
-- 4. outbox_events: publish in the order of seq, not of created_at
--
-- created_at is the start of a transaction. One that waited for the lock on a trip
-- started before the one it waited for, so its event would come first although it
-- happened second. seq is given out at the INSERT, which comes after the lock: for
-- the events of one trip it always grows.
-- -----------------------------------------------------------------------------
ALTER TABLE outbox_events
    ADD COLUMN seq bigint GENERATED ALWAYS AS IDENTITY;

DROP INDEX idx_outbox_events_pending;
CREATE INDEX idx_outbox_events_pending
    ON outbox_events (seq)
    WHERE status = 'PENDING';

-- "Is an earlier event of this trip still waiting?"
CREATE INDEX idx_outbox_events_pending_aggregate
    ON outbox_events (aggregate_id, seq)
    WHERE status = 'PENDING';


-- -----------------------------------------------------------------------------
-- 5. leases
--
-- A pod holds a job until expires_at and extends that while it works. Not an
-- advisory lock: PgBouncer gives every transaction another connection, so a lock
-- that belongs to a connection protects nothing.
-- -----------------------------------------------------------------------------
CREATE TABLE leases
(
    name       varchar(64) NOT NULL,
    owner      varchar(64) NOT NULL,
    expires_at timestamptz NOT NULL,

    CONSTRAINT pk_leases PRIMARY KEY (name)
);

COMMENT ON TABLE leases IS 'Which pod does a job that only one may do at a time, and until when.';
