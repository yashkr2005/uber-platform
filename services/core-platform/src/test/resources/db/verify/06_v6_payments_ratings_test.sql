-- =============================================================================
-- V6 guardrail tests: one payment per trip, one open charge at a time, what is paid
-- names its order, parts that add up, webhooks once, ratings once per side.
-- Uses users ...001 and ...002 of 01_v1_users_drivers_test.sql, and pg_temp.plan_of of 02.
-- =============================================================================

\warn ''
\warn '== V6: payments ============================================================='

INSERT INTO payments (payment_id, trip_id, kind, rider_id, driver_id, currency, amount, tax, platform_fee, driver_share)
VALUES ('01940000-0000-7000-8000-000000000601', '01940000-0000-7000-8000-0000000006a1', 'FARE',
        '01940000-0000-7000-8000-000000000001', '01940000-0000-7000-8000-000000000002', 'INR', 10500, 500, 2000, 8000);

SELECT pg_temp.expect_error('payments: a second one for the same trip (the event came twice)',
    $q$INSERT INTO payments (payment_id, trip_id, kind, rider_id, driver_id, currency, amount, tax, platform_fee, driver_share)
       VALUES ('01940000-0000-7000-8000-000000000602', '01940000-0000-7000-8000-0000000006a1', 'FARE',
               '01940000-0000-7000-8000-000000000001', '01940000-0000-7000-8000-000000000002', 'INR', 10500, 500, 2000, 8000)$q$,
    'uq_payments_trip');

SELECT pg_temp.expect_error('payments: parts that do not add up to the amount',
    $q$INSERT INTO payments (payment_id, trip_id, kind, rider_id, driver_id, currency, amount, tax, platform_fee, driver_share)
       VALUES ('01940000-0000-7000-8000-000000000603', '01940000-0000-7000-8000-0000000006a3', 'FARE',
               '01940000-0000-7000-8000-000000000001', '01940000-0000-7000-8000-000000000002', 'INR', 10500, 500, 2000, 8001)$q$,
    'chk_payments_parts');

INSERT INTO payment_orders (order_id, payment_id, kind, currency, amount)
VALUES ('01940000-0000-7000-8000-000000000611', '01940000-0000-7000-8000-000000000601', 'CHARGE', 'INR', 10500);

SELECT pg_temp.expect_error('payment_orders: a second open charge for the same payment (both could succeed)',
    $q$INSERT INTO payment_orders (order_id, payment_id, kind, currency, amount)
       VALUES ('01940000-0000-7000-8000-000000000612', '01940000-0000-7000-8000-000000000601', 'CHARGE', 'INR', 10500)$q$,
    'uq_payment_orders_open_charge');

SELECT pg_temp.expect_error('payment_orders: a refund that names no charge',
    $q$INSERT INTO payment_orders (order_id, payment_id, kind, currency, amount)
       VALUES ('01940000-0000-7000-8000-000000000613', '01940000-0000-7000-8000-000000000601', 'REFUND', 'INR', 100)$q$,
    'chk_payment_orders_charge');

SELECT pg_temp.expect_error('payment_orders: ended without a time',
    $q$UPDATE payment_orders SET status = 'SUCCEEDED' WHERE order_id = '01940000-0000-7000-8000-000000000611'$q$,
    'chk_payment_orders_ended');

SELECT pg_temp.expect_error('payments: paid, but nobody knows by which order',
    $q$UPDATE payments SET status = 'PAID', paid_at = now() WHERE payment_id = '01940000-0000-7000-8000-000000000601'$q$,
    'chk_payments_paid');

SELECT pg_temp.expect_error('payments: money back before it was paid',
    $q$UPDATE payments SET refunded = 1 WHERE payment_id = '01940000-0000-7000-8000-000000000601'$q$,
    'chk_payments_refunded');

UPDATE payment_orders SET status = 'SUCCEEDED', ended_at = now() WHERE order_id = '01940000-0000-7000-8000-000000000611';
UPDATE payments SET status = 'PAID', paid_at = now(), paid_by = '01940000-0000-7000-8000-000000000611'
WHERE payment_id = '01940000-0000-7000-8000-000000000601';

SELECT pg_temp.expect_error('payments: more money back than was paid',
    $q$UPDATE payments SET refunded = 10501 WHERE payment_id = '01940000-0000-7000-8000-000000000601'$q$,
    'chk_payments_refunded');

SELECT pg_temp.expect_error('payments: a rider with payments cannot be deleted from the table',
    $q$DELETE FROM users WHERE id = '01940000-0000-7000-8000-000000000001'$q$, 'fk_');

SELECT pg_temp.expect_true('payment_orders: the ones that are due are found by their small index',
    pg_temp.plan_of($q$SELECT order_id FROM payment_orders WHERE status = 'OPEN' AND next_step_at <= now() ORDER BY next_step_at LIMIT 16$q$)
        LIKE '%idx_payment_orders_due%');

SELECT pg_temp.expect_true('payments: "does this rider owe us something?" uses its small index',
    pg_temp.plan_of($q$SELECT trip_id FROM payments WHERE rider_id = '01940000-0000-7000-8000-000000000001' AND status IN ('PENDING', 'FAILED') LIMIT 1$q$)
        LIKE '%idx_payments_not_paid%');

\warn ''
\warn '== V6: ledger, webhooks, comparison ========================================='

SET CONSTRAINTS ALL IMMEDIATE;
SELECT pg_temp.expect_error('ledger: a kind of money event nobody knows',
    $q$INSERT INTO ledger_transactions (transaction_id, idempotency_key, transaction_type, currency)
       VALUES ('01940000-0000-7000-8000-000000000621', 'v6-test', 'GIFT', 'INR')$q$,
    'chk_ledger_transactions_type');

INSERT INTO payment_webhooks (event_id, order_id, type, result)
VALUES ('evt_1', '01940000-0000-7000-8000-000000000611', 'charge.succeeded', 'APPLIED');

SELECT pg_temp.expect_error('payment_webhooks: the same event a second time',
    $q$INSERT INTO payment_webhooks (event_id, order_id, type, result)
       VALUES ('evt_1', '01940000-0000-7000-8000-000000000611', 'charge.failed', 'APPLIED')$q$,
    'pk_payment_webhooks');

INSERT INTO reconciliations (day, trips, payments, statement, differences) VALUES ('2026-01-01', 1, 1, 1, 1);
INSERT INTO reconciliation_differences (day, kind, subject_id) VALUES ('2026-01-01', 'UNKNOWN_TO_US', '01940000-0000-7000-8000-000000000611');

SELECT pg_temp.expect_error('reconciliations: a day is compared once; a repetition replaces it',
    $q$INSERT INTO reconciliations (day, trips, payments, statement, differences) VALUES ('2026-01-01', 1, 1, 1, 0)$q$,
    'pk_reconciliations');

DELETE FROM reconciliations WHERE day = '2026-01-01';
SELECT pg_temp.expect_true('reconciliations: the differences go with their day',
    (SELECT count(*) = 0 FROM reconciliation_differences WHERE day = '2026-01-01'));

\warn ''
\warn '== V6: ratings =============================================================='

INSERT INTO trip_ratings (trip_id, rated_by, rated_id, stars)
VALUES ('01940000-0000-7000-8000-0000000006a1', 'RIDER', '01940000-0000-7000-8000-000000000002', 5);

SELECT pg_temp.expect_error('trip_ratings: the same side twice',
    $q$INSERT INTO trip_ratings (trip_id, rated_by, rated_id, stars)
       VALUES ('01940000-0000-7000-8000-0000000006a1', 'RIDER', '01940000-0000-7000-8000-000000000002', 1)$q$,
    'pk_trip_ratings');

SELECT pg_temp.expect_error('trip_ratings: six stars',
    $q$INSERT INTO trip_ratings (trip_id, rated_by, rated_id, stars)
       VALUES ('01940000-0000-7000-8000-0000000006a1', 'DRIVER', '01940000-0000-7000-8000-000000000001', 6)$q$,
    'chk_trip_ratings_stars');

SELECT pg_temp.expect_error('rating_totals: sums that no ratings can give',
    $q$INSERT INTO rating_totals (user_id, stars, ratings) VALUES ('01940000-0000-7000-8000-000000000002', 11, 2)$q$,
    'chk_rating_totals_possible');
