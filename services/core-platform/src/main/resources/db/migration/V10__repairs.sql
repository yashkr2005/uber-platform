-- =============================================================================
-- V10: what the audit of December 2026 has found.
--
--   1. payment_orders : which refund a refund replaces, so that one debt is paid
--                       back once; orders that were withdrawn; two indexes.
--   2. payments       : who owes something, also while they are trying again.
--   3. active_trips   : since when a driver has really been waiting at the pickup.
--   4. outbox_events  : cleaned up before it grows.
--   5. trips          : one index less to write.
--
-- Only adds, or loosens a rule: the version before this one keeps running next to it.
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. payment_orders
--
-- A refund that failed goes out again as a new order. If the bank then says that the
-- first one went through after all, the second must not go out as well. So each
-- replacement names the first refund: all orders with the same name are one debt.
--
-- CANCELLED: withdrawn before the provider has heard of it.
-- -----------------------------------------------------------------------------
ALTER TABLE payment_orders
    ADD COLUMN refund_of uuid,
    ADD CONSTRAINT fk_payment_orders_refund_of FOREIGN KEY (refund_of) REFERENCES payment_orders (order_id) ON DELETE RESTRICT,
    ADD CONSTRAINT chk_payment_orders_refund_of CHECK (refund_of IS NULL OR kind = 'RETURN' AND refund_of <> order_id),
    DROP CONSTRAINT chk_payment_orders_status,
    ADD CONSTRAINT chk_payment_orders_status CHECK (status IN ('OPEN', 'SUCCEEDED', 'FAILED', 'CANCELLED'));

-- Replacements from before this version: the oldest refund of the same charge and amount that had failed by then.
UPDATE payment_orders r
SET refund_of = f.first_id
FROM (SELECT later.order_id, min(first.order_id::text)::uuid AS first_id
      FROM payment_orders later
               JOIN payment_orders first ON first.payment_id = later.payment_id AND first.charge_id = later.charge_id AND first.amount = later.amount
          AND first.kind <> 'CHARGE' AND first.status = 'FAILED' AND first.ended_at <= later.created_at AND first.order_id <> later.order_id
      WHERE later.kind = 'RETURN'
      GROUP BY later.order_id) f
WHERE f.order_id = r.order_id;

-- "Is there a refund that nobody sends any more?" is asked every few seconds.
CREATE INDEX idx_payment_orders_refund_failed
    ON payment_orders (payment_id)
    WHERE status = 'FAILED' AND kind <> 'CHARGE';

-- The orders of a day, by our clock and by the provider's. order_id does not say it any more: it is
-- calculated from the trip, so that the same order has the same ID also after a backup was restored.
CREATE INDEX idx_payment_orders_times
    ON payment_orders USING brin (created_at, provider_created_at) WITH (pages_per_range = 32, autosummarize = on);


-- -----------------------------------------------------------------------------
-- 2. payments: "may this rider book, or delete their account?"
-- -----------------------------------------------------------------------------
CREATE INDEX idx_payments_not_paid
    ON payments (rider_id)
    WHERE status IN ('PENDING', 'FAILED');

DROP INDEX idx_payments_owed;


-- -----------------------------------------------------------------------------
-- 3. active_trips.waiting_since
--
-- Set when the driver says "I am here" and their phone was near the pickup. Only
-- this time counts for the fee of a rider who does not come. NULL: not there, or
-- we do not know. Then the ride goes on as always, and nobody owes a fee.
-- -----------------------------------------------------------------------------
ALTER TABLE active_trips
    ADD COLUMN waiting_since timestamptz;

-- Drivers that are waiting while this version starts.
UPDATE active_trips a
SET waiting_since = t.arrived_at
FROM trips t
WHERE t.trip_id = a.trip_id
  AND t.created_at = a.trip_created_at
  AND t.status = 'DRIVER_ARRIVED';


-- -----------------------------------------------------------------------------
-- 4. outbox_events: an event waits for a moment, is sent, and is kept for 7 days. What waits
-- is found through a small index, five times a second, and each event that was sent leaves a
-- dead entry in it until the next VACUUM. With the usual 20 % of a week's events that is
-- millions; and VACUUM would leave the index alone when only few pages of the table changed.
-- -----------------------------------------------------------------------------
ALTER TABLE outbox_events
    SET (autovacuum_vacuum_scale_factor = 0.01, autovacuum_vacuum_threshold = 1000,
        autovacuum_vacuum_insert_scale_factor = 0.05, vacuum_index_cleanup = on);


-- -----------------------------------------------------------------------------
-- 5. trips: active_trips (V4) answers "has this rider a trip?" since Day 19.
-- -----------------------------------------------------------------------------
DROP INDEX idx_trips_active_rider;
