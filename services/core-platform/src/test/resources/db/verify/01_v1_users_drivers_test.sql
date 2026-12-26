-- =============================================================================
-- V1 guardrail tests: UUIDv7, users, drivers.
-- Each test prints "PASS ..." or raises "FAIL ..." (non-zero exit).
-- =============================================================================

\warn ''
\warn '== UUIDv7 =================================================================='

SELECT pg_temp.expect_true('UUIDv7: version nibble = 7 and RFC variant on 10k ids',
    (SELECT bool_and(substr(id::text, 15, 1) = '7' AND substr(id::text, 20, 1) IN ('8', '9', 'a', 'b'))
     FROM (SELECT uuid_generate_v7() AS id FROM generate_series(1, 10000)) s));

SELECT pg_temp.expect_true('UUIDv7: 100k ids are unique',
    (SELECT count(DISTINCT id) = 100000
     FROM (SELECT uuid_generate_v7() AS id FROM generate_series(1, 100000)) s));

-- Across different milliseconds ordering is guaranteed (timestamp prefix).
DO
$$
    DECLARE
        a uuid := uuid_generate_v7();
        b uuid;
    BEGIN
        PERFORM pg_sleep(0.002);
        b := uuid_generate_v7();
        PERFORM pg_temp.expect_true('UUIDv7: later id sorts after earlier id', b > a);
    END
$$;

-- The first 48 bits must decode back to "now" (proves the timestamp layout).
SELECT pg_temp.expect_true('UUIDv7: embedded 48-bit ms timestamp is within 1s of now',
    (SELECT abs(extract(epoch FROM
                to_timestamp(('x' || encode(substring(uuid_send(uuid_generate_v7()) FROM 1 FOR 6), 'hex'))
                                 ::bit(48)::bigint / 1000.0) - clock_timestamp())) < 1));

\warn ''
\warn '== users ==================================================================='

-- Fixtures (hex strings stand in for real HMACs / ciphertexts).
INSERT INTO users (id, role, phone_hash, phone_encrypted, full_name, password_hash, city_id, email)
VALUES ('01940000-0000-7000-8000-000000000001', 'DRIVER', repeat('a', 64), decode(repeat('ab', 40), 'hex'),
        'Ravi Kumar', '$argon2id$v=19$stub', 'BLR', 'ravi@example.com'),
       ('01940000-0000-7000-8000-000000000002', 'RIDER', repeat('b', 64), decode(repeat('ab', 40), 'hex'),
        'Asha Rao', '$argon2id$v=19$stub', 'BLR', NULL);

WITH ins AS (
    INSERT INTO users (role, phone_hash, phone_encrypted, full_name, password_hash, city_id)
        VALUES ('ADMIN', repeat('e', 64), decode(repeat('ab', 40), 'hex'), 'Ops', 'h', 'BLR')
        RETURNING id)
SELECT pg_temp.expect_true('users: id defaults to a UUIDv7 when not supplied', substr(id::text, 15, 1) = '7')
FROM ins;

SELECT pg_temp.expect_error('users: unknown role',
    $q$INSERT INTO users (role, phone_hash, phone_encrypted, full_name, password_hash, city_id)
       VALUES ('SUPERUSER', repeat('c', 64), decode(repeat('ab', 40), 'hex'), 'X', 'h', 'BLR')$q$,
    'chk_users_role');

SELECT pg_temp.expect_error('users: raw phone number stored instead of HMAC',
    $q$INSERT INTO users (role, phone_hash, phone_encrypted, full_name, password_hash, city_id)
       VALUES ('RIDER', '+919876543210', decode(repeat('ab', 40), 'hex'), 'X', 'h', 'BLR')$q$,
    'chk_users_phone_hash_format');

SELECT pg_temp.expect_error('users: duplicate phone among live accounts',
    $q$INSERT INTO users (role, phone_hash, phone_encrypted, full_name, password_hash, city_id)
       VALUES ('RIDER', repeat('a', 64), decode(repeat('ab', 40), 'hex'), 'Dup', 'h', 'BLR')$q$,
    'uq_users_phone_hash_live');

SELECT pg_temp.expect_error('users: duplicate email differing only in case',
    $q$INSERT INTO users (role, phone_hash, phone_encrypted, full_name, password_hash, city_id, email)
       VALUES ('RIDER', repeat('c', 64), decode(repeat('ab', 40), 'hex'), 'X', 'h', 'BLR', 'RAVI@Example.com')$q$,
    'uq_users_email_live');

-- Soft-deleted user frees the phone number for re-registration.
INSERT INTO users (id, role, phone_hash, phone_encrypted, full_name, password_hash, city_id)
VALUES ('01940000-0000-7000-8000-000000000009', 'RIDER', repeat('d', 64), decode(repeat('ab', 40), 'hex'),
        'Old Account', 'h', 'BLR');
UPDATE users SET deleted_at = now() WHERE id = '01940000-0000-7000-8000-000000000009';
INSERT INTO users (role, phone_hash, phone_encrypted, full_name, password_hash, city_id)
VALUES ('RIDER', repeat('d', 64), decode(repeat('ab', 40), 'hex'), 'New Account', 'h', 'BLR');
SELECT pg_temp.expect_true('users: soft-deleted phone can re-register',
    (SELECT count(*) = 2 FROM users WHERE phone_hash = repeat('d', 64)));

-- updated_at trigger: an explicit attempt to back-date updated_at must be
-- overridden by the trigger. Without the trigger the row would keep the
-- back-dated value and the assertion below would fail.
UPDATE users SET created_at = now() - interval '1 day', updated_at = now() - interval '1 day'
WHERE id = '01940000-0000-7000-8000-000000000002';
SELECT pg_temp.expect_true('users: trigger stamps updated_at on UPDATE',
    (SELECT updated_at = now() FROM users WHERE id = '01940000-0000-7000-8000-000000000002'));

\warn ''
\warn '== drivers ================================================================='

INSERT INTO drivers (driver_id, city_id, vehicle_tier, vehicle_plate, vehicle_model, license_number_hash)
VALUES ('01940000-0000-7000-8000-000000000001', 'BLR', 'MINI', 'KA01AB1234', 'Swift Dzire', repeat('1', 64));

SELECT pg_temp.expect_error('drivers: KYC-PENDING driver goes AVAILABLE',
    $q$UPDATE drivers SET current_status = 'AVAILABLE'
       WHERE driver_id = '01940000-0000-7000-8000-000000000001'$q$,
    'chk_drivers_online_requires_kyc');

SELECT pg_temp.expect_error('drivers: driver profile attached to a RIDER account',
    $q$INSERT INTO drivers (driver_id, city_id, vehicle_tier, vehicle_plate, vehicle_model, license_number_hash)
       VALUES ('01940000-0000-7000-8000-000000000002', 'BLR', 'MINI', 'KA01ZZ0001', 'Alto', repeat('2', 64))$q$,
    'fk_drivers_user');

SELECT pg_temp.expect_error('drivers: un-normalized plate ("KA-01 AB 1234")',
    $q$UPDATE drivers SET vehicle_plate = 'KA-01 AB 1234'
       WHERE driver_id = '01940000-0000-7000-8000-000000000001'$q$,
    'chk_drivers_vehicle_plate_normalized');

SELECT pg_temp.expect_error('drivers: rating above 5.00',
    $q$UPDATE drivers SET rating_avg = 5.10
       WHERE driver_id = '01940000-0000-7000-8000-000000000001'$q$,
    'chk_drivers_rating');

SELECT pg_temp.expect_error('users: changing a driver''s role to RIDER',
    $q$UPDATE users SET role = 'RIDER' WHERE id = '01940000-0000-7000-8000-000000000001'$q$,
    'fk_drivers_user');

SELECT pg_temp.expect_error('users: hard-deleting a user that has a driver profile',
    $q$DELETE FROM users WHERE id = '01940000-0000-7000-8000-000000000001'$q$,
    'fk_drivers_user');

UPDATE drivers SET kyc_status = 'APPROVED', current_status = 'AVAILABLE'
WHERE driver_id = '01940000-0000-7000-8000-000000000001';
SELECT pg_temp.expect_true('drivers: APPROVED driver can go AVAILABLE',
    (SELECT current_status = 'AVAILABLE'
     FROM drivers WHERE driver_id = '01940000-0000-7000-8000-000000000001'));

SELECT pg_temp.expect_error('drivers: suspending a driver who is online',
    $q$UPDATE drivers SET kyc_status = 'SUSPENDED', kyc_reason = 'complaints'
       WHERE driver_id = '01940000-0000-7000-8000-000000000001'$q$,
    'chk_drivers_online_requires_kyc');

-- Second driver to test the fraud-prevention unique indexes.
INSERT INTO users (id, role, phone_hash, phone_encrypted, full_name, password_hash, city_id)
VALUES ('01940000-0000-7000-8000-000000000003', 'DRIVER', repeat('f', 64), decode(repeat('ab', 40), 'hex'),
        'Second Driver', 'h', 'BLR');

SELECT pg_temp.expect_error('drivers: same vehicle plate on a second account',
    $q$INSERT INTO drivers (driver_id, city_id, vehicle_tier, vehicle_plate, vehicle_model, license_number_hash)
       VALUES ('01940000-0000-7000-8000-000000000003', 'BLR', 'MINI', 'KA01AB1234', 'Swift', repeat('3', 64))$q$,
    'uq_drivers_vehicle_plate');

SELECT pg_temp.expect_error('drivers: same licence on a second account',
    $q$INSERT INTO drivers (driver_id, city_id, vehicle_tier, vehicle_plate, vehicle_model, license_number_hash)
       VALUES ('01940000-0000-7000-8000-000000000003', 'BLR', 'MINI', 'KA05XY9999', 'Swift', repeat('1', 64))$q$,
    'uq_drivers_license_number_hash');
