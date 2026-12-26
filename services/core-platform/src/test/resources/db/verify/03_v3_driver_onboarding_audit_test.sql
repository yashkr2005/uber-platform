-- =============================================================================
-- V3 guardrail tests: refusal reasons, plates and licences, the indexes of the
-- review queue and of drivers on duty, the append-only audit log.
-- Uses the driver ...001 (APPROVED, AVAILABLE, KA01AB1234) and the user ...003
-- (DRIVER without a profile) of 01_v1_users_drivers_test.sql.
-- =============================================================================

\warn ''
\warn '== drivers: KYC (V3) ======================================================='

SELECT pg_temp.expect_error('drivers: suspended without a reason',
    $q$UPDATE drivers SET kyc_status = 'SUSPENDED', current_status = 'OFFLINE'
       WHERE driver_id = '01940000-0000-7000-8000-000000000001'$q$,
    'chk_drivers_refusal_has_reason');

SELECT pg_temp.expect_error('drivers: a blank reason',
    $q$UPDATE drivers SET kyc_status = 'SUSPENDED', current_status = 'OFFLINE', kyc_reason = '  '
       WHERE driver_id = '01940000-0000-7000-8000-000000000001'$q$,
    'chk_drivers_kyc_reason_not_blank');

SELECT pg_temp.expect_error('drivers: a reason that outlives the refusal',
    $q$UPDATE drivers SET kyc_reason = 'old news'
       WHERE driver_id = '01940000-0000-7000-8000-000000000001'$q$,
    'chk_drivers_refusal_has_reason');

-- A refused application lets the real owner of the car and licence in ...
UPDATE drivers SET kyc_status = 'REJECTED', current_status = 'OFFLINE', kyc_reason = 'not your car'
WHERE driver_id = '01940000-0000-7000-8000-000000000001';
INSERT INTO drivers (driver_id, city_id, vehicle_tier, vehicle_plate, vehicle_model, license_number_hash)
VALUES ('01940000-0000-7000-8000-000000000003', 'BLR', 'MINI', 'KA01AB1234', 'Swift Dzire', repeat('1', 64));
SELECT pg_temp.expect_true('drivers: a refused application does not block the plate and licence for others',
    (SELECT count(*) = 2 FROM drivers WHERE vehicle_plate = 'KA01AB1234'));

-- ... and cannot come back while they are taken.
SELECT pg_temp.expect_error('drivers: reopening a refused application whose plate is taken by now',
    $q$UPDATE drivers SET kyc_status = 'UNDER_REVIEW', kyc_reason = NULL
       WHERE driver_id = '01940000-0000-7000-8000-000000000001'$q$,
    'uq_drivers_vehicle_plate');

-- A suspended driver cannot come back with a second account for the same car.
UPDATE drivers SET kyc_status = 'APPROVED' WHERE driver_id = '01940000-0000-7000-8000-000000000003';
UPDATE drivers SET kyc_status = 'SUSPENDED', kyc_reason = 'complaints'
WHERE driver_id = '01940000-0000-7000-8000-000000000003';
SELECT pg_temp.expect_error('drivers: a new application with the car of a suspended driver',
    $q$UPDATE drivers SET kyc_status = 'PENDING', kyc_reason = NULL
       WHERE driver_id = '01940000-0000-7000-8000-000000000001'$q$,
    'uq_drivers_vehicle_plate');

-- Both page queries read their index in order: no sort, no scan of all drivers
-- (plan_of: see 02_v2_...).
SELECT pg_temp.expect_true('drivers: the review queue is read from its index, already in order',
    plan LIKE '%idx_drivers_kyc_queue%' AND plan NOT LIKE '%Sort%')
FROM pg_temp.plan_of($q$SELECT * FROM drivers WHERE city_id = 'BLR' AND kyc_status IN ('PENDING', 'UNDER_REVIEW')
    AND driver_id > '01940000-0000-7000-8000-000000000001' ORDER BY driver_id LIMIT 50$q$) plan;
SELECT pg_temp.expect_true('drivers: everybody on duty is read from the index, already in order',
    plan LIKE '%idx_drivers_on_duty%' AND plan NOT LIKE '%Sort%')
FROM pg_temp.plan_of($q$SELECT * FROM drivers WHERE current_status <> 'OFFLINE'
    AND driver_id > '01940000-0000-7000-8000-000000000001' ORDER BY driver_id LIMIT 500$q$) plan;

\warn ''
\warn '== admin_audit_log ========================================================='

INSERT INTO admin_audit_log (admin_id, action, target_type, target_id, details)
VALUES ((SELECT id FROM users WHERE role = 'ADMIN' LIMIT 1), 'DRIVER_SUSPEND', 'DRIVER',
        '01940000-0000-7000-8000-000000000003', '{"reason": "complaints"}'),
       (NULL, 'ADMIN_CREATE', 'USER', '01940000-0000-7000-8000-000000000003', '{}');

SELECT pg_temp.expect_error('audit log: changing an entry',
    $q$UPDATE admin_audit_log SET action = 'DRIVER_APPROVE'$q$, 'append-only');
SELECT pg_temp.expect_error('audit log: deleting an entry',
    $q$DELETE FROM admin_audit_log$q$, 'append-only');
SELECT pg_temp.expect_error('audit log: emptying the table',
    $q$TRUNCATE admin_audit_log$q$, 'append-only');
SELECT pg_temp.expect_error('audit log: an admin who does not exist',
    $q$INSERT INTO admin_audit_log (admin_id, action, target_type, target_id)
       VALUES ('01940000-0000-7000-8000-00000000dead', 'DRIVER_APPROVE', 'DRIVER', '01940000-0000-7000-8000-000000000003')$q$,
    'fk_admin_audit_log_admin');
SELECT pg_temp.expect_error('audit log: an action that is free text',
    $q$INSERT INTO admin_audit_log (action, target_type, target_id)
       VALUES ('did something', 'DRIVER', '01940000-0000-7000-8000-000000000003')$q$,
    'chk_admin_audit_log_action');
