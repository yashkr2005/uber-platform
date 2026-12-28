-- =============================================================================
-- V10 guardrail tests: refunds of one debt belong together, and can be withdrawn; what is
-- asked every few seconds has its small index. Uses the payment ...601 of 06.
-- =============================================================================

\warn ''
\warn '== V10: repairs =============================================================='

-- A refund, refused by the bank, and the one that goes out in its place.
INSERT INTO payment_orders (order_id, payment_id, kind, charge_id, currency, amount, status, ended_at)
VALUES ('01940000-0000-7000-8000-000000000a01', '01940000-0000-7000-8000-000000000601', 'REFUND',
        '01940000-0000-7000-8000-000000000611', 'INR', 100, 'FAILED', now());
INSERT INTO payment_orders (order_id, payment_id, kind, charge_id, refund_of, currency, amount)
VALUES ('01940000-0000-7000-8000-000000000a02', '01940000-0000-7000-8000-000000000601', 'RETURN',
        '01940000-0000-7000-8000-000000000611', '01940000-0000-7000-8000-000000000a01', 'INR', 100);

SELECT pg_temp.expect_error('payment_orders: a refund in place of itself',
    $q$UPDATE payment_orders SET refund_of = order_id WHERE order_id = '01940000-0000-7000-8000-000000000a02'$q$,
    'chk_payment_orders_refund_of');

SELECT pg_temp.expect_error('payment_orders: in place of one that nobody knows',
    $q$UPDATE payment_orders SET refund_of = '01940000-0000-7000-8000-000000000aff' WHERE order_id = '01940000-0000-7000-8000-000000000a02'$q$,
    'fk_payment_orders_refund_of');

SELECT pg_temp.expect_error('payment_orders: a charge never replaces a refund',
    $q$UPDATE payment_orders SET refund_of = '01940000-0000-7000-8000-000000000a01' WHERE order_id = '01940000-0000-7000-8000-000000000611'$q$,
    'chk_payment_orders_refund_of');

SELECT pg_temp.expect_error('payment_orders: withdrawn, but nobody knows when',
    $q$UPDATE payment_orders SET status = 'CANCELLED' WHERE order_id = '01940000-0000-7000-8000-000000000a02'$q$,
    'chk_payment_orders_ended');

UPDATE payment_orders SET status = 'CANCELLED', ended_at = now() WHERE order_id = '01940000-0000-7000-8000-000000000a02';

SELECT pg_temp.expect_true('payment_orders: "which refunds has the bank refused?" uses its small index',
    pg_temp.plan_of($q$SELECT payment_id FROM payment_orders WHERE status = 'FAILED' AND kind <> 'CHARGE'$q$)
        LIKE '%idx_payment_orders_refund_failed%');

SELECT pg_temp.expect_true('trips: an index that nobody asked is gone', to_regclass('idx_trips_active_rider') IS NULL);

SET LOCAL ROLE uber_app;
UPDATE active_trips SET waiting_since = now() WHERE FALSE;
RESET ROLE;
SELECT pg_temp.expect_true('uber_app: may write since when a driver waits', TRUE);
