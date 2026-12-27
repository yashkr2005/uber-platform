-- =============================================================================
-- V6: payments, the daily comparison of the books, ratings.
--
--   1. ledger_transactions : more kinds of money events
--   2. payments            : what a trip costs whom; at most one per trip
--   3. payment_orders      : what we ask the payment provider to do, and what came of it
--   4. payment_webhooks    : which message of the provider did what; each counts once
--   5. reconciliations     : trips, ledger and the provider's statement, compared every day
--   6. ratings             : stars that rider and driver give each other
--
-- The ledger itself is the one of V2. Payments, orders and ratings point to users,
-- who are never deleted (V5 empties the row of a deleted account, and keeps it).
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. The ledger learns the difference between owing and paying
--
--   TRIP_CHARGE / CANCELLATION_FEE   the rider owes; driver, platform and tax office are owed
--   PAYMENT_RECEIVED                 the provider has the rider's money; the rider owes nothing
--   TRIP_REFUND                      we owe the rider something back
--   REFUND_PAID                      the provider has returned it
--
-- With one entry for both, a trip whose card was declined would either not be in the
-- books at all, or look as if it had been paid.
-- -----------------------------------------------------------------------------
ALTER TABLE ledger_transactions
    DROP CONSTRAINT chk_ledger_transactions_type,
    ADD CONSTRAINT chk_ledger_transactions_type CHECK (transaction_type IN (
        'TRIP_CHARGE', 'CANCELLATION_FEE', 'PAYMENT_RECEIVED', 'TRIP_REFUND', 'REFUND_PAID',
        'DRIVER_PAYOUT', 'ADJUSTMENT'));


-- -----------------------------------------------------------------------------
-- 2. payments
--
-- uq_payments_trip is the rule "one charge per trip". The event that a trip is over may
-- come ten times and on two pods at once: the second INSERT does nothing.
--
-- The parts are fixed when the trip ends. If the platform fee changes tomorrow, a refund
-- of today's trip still takes back what was given.
-- -----------------------------------------------------------------------------
CREATE TABLE payments
(
    payment_id   uuid        NOT NULL,                      -- UUIDv7: its order is the order of time
    trip_id      uuid        NOT NULL,                      -- no foreign key: trips are archived by month (V2)
    kind         varchar(20) NOT NULL,
    rider_id     uuid        NOT NULL,
    driver_id    uuid        NOT NULL,

    currency     char(3)     NOT NULL,
    amount       bigint      NOT NULL,                      -- what the rider pays, tax included
    tax          bigint      NOT NULL,
    platform_fee bigint      NOT NULL,
    driver_share bigint      NOT NULL,

    status       varchar(10) NOT NULL DEFAULT 'PENDING',
    refunded     bigint      NOT NULL DEFAULT 0,            -- decided, not yet necessarily arrived
    failure_code varchar(64),                               -- the provider's word for why it was declined
    created_at   timestamptz NOT NULL DEFAULT now(),
    paid_at      timestamptz,
    paid_by      uuid,                                      -- the order that brought the money; a refund names it

    CONSTRAINT pk_payments PRIMARY KEY (payment_id),
    CONSTRAINT uq_payments_trip UNIQUE (trip_id),
    CONSTRAINT fk_payments_rider FOREIGN KEY (rider_id) REFERENCES users (id) ON DELETE RESTRICT,
    CONSTRAINT fk_payments_driver FOREIGN KEY (driver_id) REFERENCES users (id) ON DELETE RESTRICT,

    CONSTRAINT chk_payments_kind CHECK (kind IN ('FARE', 'CANCELLATION_FEE')),
    CONSTRAINT chk_payments_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_payments_parts CHECK (
        amount > 0 AND tax >= 0 AND platform_fee >= 0 AND driver_share >= 0
            AND tax + platform_fee + driver_share = amount),
    CONSTRAINT chk_payments_status CHECK (status IN (
                                                     'PENDING',     -- the provider has not decided yet
                                                     'PAID',
                                                     'FAILED',      -- declined: the rider owes it
                                                     'WAIVED'       -- never paid, and support let it go
        )),
    CONSTRAINT chk_payments_refunded CHECK (
        refunded BETWEEN 0 AND amount AND (refunded = 0 OR status = 'PAID')),
    CONSTRAINT chk_payments_paid CHECK (
        (status = 'PAID') = (paid_at IS NOT NULL) AND (status = 'PAID') = (paid_by IS NOT NULL))
);

-- "Does this rider owe us something?", asked at every booking. Only the few who do are in it.
CREATE INDEX idx_payments_owed
    ON payments (rider_id)
    WHERE status = 'FAILED';

COMMENT ON TABLE payments IS 'What a trip costs whom: at most one per trip, for a completed ride or a cancellation fee.';


-- -----------------------------------------------------------------------------
-- 3. payment_orders
--
-- order_id is also the key we send to the provider: whatever is sent again with the same
-- one is done once. So a call without an answer can simply be repeated.
--
-- next_step_at works like that of active_trips: a pod that takes an order moves it a
-- minute ahead, and if the pod dies, the order is due again by itself.
-- -----------------------------------------------------------------------------
CREATE TABLE payment_orders
(
    order_id            uuid        NOT NULL,               -- UUIDv7
    payment_id          uuid        NOT NULL,
    kind                varchar(10) NOT NULL,
    charge_id           uuid,                               -- of which charge the money goes back
    currency            char(3)     NOT NULL,
    amount              bigint      NOT NULL,

    status              varchar(10) NOT NULL DEFAULT 'OPEN',
    provider_ref        varchar(64),                        -- NULL: the provider has not confirmed that it knows this order
    provider_created_at timestamptz,                        -- by the provider's clock: on which day's statement it is
    failure_code        varchar(64),
    tries               integer     NOT NULL DEFAULT 0,
    next_step_at        timestamptz NOT NULL DEFAULT now(),
    created_at          timestamptz NOT NULL DEFAULT now(),
    ended_at            timestamptz,

    CONSTRAINT pk_payment_orders PRIMARY KEY (order_id),
    CONSTRAINT fk_payment_orders_payment FOREIGN KEY (payment_id) REFERENCES payments (payment_id) ON DELETE RESTRICT,
    CONSTRAINT fk_payment_orders_charge FOREIGN KEY (charge_id) REFERENCES payment_orders (order_id) ON DELETE RESTRICT,

    CONSTRAINT chk_payment_orders_kind CHECK (kind IN (
                                                       'CHARGE',
                                                       'REFUND',    -- support has decided it
                                                       'RETURN'     -- money that came twice, or a refund that has to go out again
        )),
    CONSTRAINT chk_payment_orders_charge CHECK ((kind = 'CHARGE') = (charge_id IS NULL)),
    CONSTRAINT chk_payment_orders_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_payment_orders_amount CHECK (amount > 0),
    CONSTRAINT chk_payment_orders_status CHECK (status IN ('OPEN', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT chk_payment_orders_ended CHECK ((status = 'OPEN') = (ended_at IS NULL)),
    CONSTRAINT chk_payment_orders_tries CHECK (tries >= 0)
);

-- "Which orders need a look now?", asked every second. Finished ones are not in it.
CREATE INDEX idx_payment_orders_due
    ON payment_orders (next_step_at)
    WHERE status = 'OPEN';

CREATE INDEX idx_payment_orders_payment
    ON payment_orders (payment_id);

-- A payment is charged by one order at a time. Two at once could both succeed.
CREATE UNIQUE INDEX uq_payment_orders_open_charge
    ON payment_orders (payment_id)
    WHERE status = 'OPEN' AND kind = 'CHARGE';

ALTER TABLE payments
    ADD CONSTRAINT fk_payments_paid_by FOREIGN KEY (paid_by) REFERENCES payment_orders (order_id) ON DELETE RESTRICT;

COMMENT ON TABLE payment_orders IS 'Requests to the payment provider, repeated with the same ID until it is known what came of them.';


-- -----------------------------------------------------------------------------
-- 4. payment_webhooks
--
-- Kept for 90 days: when a rider or the provider asks which message changed what.
-- Without the content, which repeats what payment_orders says.
-- -----------------------------------------------------------------------------
CREATE TABLE payment_webhooks
(
    event_id    varchar(64) NOT NULL,                       -- the provider's
    order_id    uuid,                                       -- no foreign key: it may name one we do not know
    type        varchar(40) NOT NULL,
    result      varchar(20) NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT pk_payment_webhooks PRIMARY KEY (event_id),
    CONSTRAINT chk_payment_webhooks_event_id CHECK (event_id ~ '^[A-Za-z0-9_-]{1,64}$')
);

-- Rows arrive in the order of time, so a BRIN index of a few kB finds the old ones.
CREATE INDEX idx_payment_webhooks_received
    ON payment_webhooks USING brin (received_at);


-- -----------------------------------------------------------------------------
-- 5. The daily comparison
-- -----------------------------------------------------------------------------

-- What the provider says it has done, copied once a day.
CREATE TABLE payment_statements
(
    order_id   uuid        NOT NULL,
    day        date        NOT NULL,
    kind       varchar(10) NOT NULL,
    status     varchar(10) NOT NULL,
    currency   char(3)     NOT NULL,
    amount     bigint      NOT NULL,

    CONSTRAINT pk_payment_statements PRIMARY KEY (day, order_id)
);

CREATE TABLE reconciliations
(
    day         date        NOT NULL,
    trips       bigint      NOT NULL,
    payments    bigint      NOT NULL,
    statement   bigint      NOT NULL,
    differences bigint      NOT NULL,
    finished_at timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT pk_reconciliations PRIMARY KEY (day)
);

CREATE TABLE reconciliation_differences
(
    day        date        NOT NULL,
    kind       varchar(30) NOT NULL,
    subject_id uuid        NOT NULL,                        -- a trip or an order, depending on the kind
    expected   varchar(64),
    found      varchar(64),

    CONSTRAINT pk_reconciliation_differences PRIMARY KEY (day, kind, subject_id),
    CONSTRAINT fk_reconciliation_differences_day FOREIGN KEY (day) REFERENCES reconciliations (day) ON DELETE CASCADE
);

COMMENT ON TABLE reconciliations IS 'One row per compared day. No row means: nobody has checked that day.';


-- -----------------------------------------------------------------------------
-- 6. Ratings
-- -----------------------------------------------------------------------------
CREATE TABLE trip_ratings
(
    trip_id    uuid        NOT NULL,
    rated_by   varchar(6)  NOT NULL,                        -- each side once
    rated_id   uuid        NOT NULL,                        -- who got the stars
    stars      smallint    NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT pk_trip_ratings PRIMARY KEY (trip_id, rated_by),
    CONSTRAINT fk_trip_ratings_rated FOREIGN KEY (rated_id) REFERENCES users (id) ON DELETE RESTRICT,
    CONSTRAINT chk_trip_ratings_by CHECK (rated_by IN ('RIDER', 'DRIVER')),
    CONSTRAINT chk_trip_ratings_stars CHECK (stars BETWEEN 1 AND 5)
);

-- The sums, so that nobody has to add up 20,000 ratings to show one number.
CREATE TABLE rating_totals
(
    user_id uuid    NOT NULL,
    stars   bigint  NOT NULL,
    ratings integer NOT NULL,

    CONSTRAINT pk_rating_totals PRIMARY KEY (user_id),
    CONSTRAINT fk_rating_totals_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE RESTRICT,
    CONSTRAINT chk_rating_totals_possible CHECK (ratings > 0 AND stars BETWEEN ratings AND 5 * ratings::bigint)
);
