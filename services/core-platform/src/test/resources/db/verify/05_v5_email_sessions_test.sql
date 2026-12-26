-- =============================================================================
-- V5 guardrail tests: e-mail addresses are stored as hash and ciphertext only, one
-- live account per address; the generation of the logins.
-- Uses users ...001 and ...002 of 01_v1_users_drivers_test.sql.
-- =============================================================================

\warn ''
\warn '== V5: e-mail addresses ====================================================='

UPDATE users SET email_hash = repeat('5a', 32), email_encrypted = decode(repeat('ab', 40), 'hex')
WHERE id = '01940000-0000-7000-8000-000000000001';

SELECT pg_temp.expect_error('users: a second live account with the same address',
    $q$UPDATE users SET email_hash = repeat('5a', 32), email_encrypted = decode(repeat('cd', 40), 'hex')
       WHERE id = '01940000-0000-7000-8000-000000000002'$q$,
    'uq_users_email_hash_live');

SELECT pg_temp.expect_error('users: a readable address instead of its hash',
    $q$UPDATE users SET email_hash = 'asha@example.com', email_encrypted = decode(repeat('ab', 40), 'hex')
       WHERE id = '01940000-0000-7000-8000-000000000002'$q$,
    'chk_users_email_hash_format');

SELECT pg_temp.expect_error('users: a hash without the address it belongs to',
    $q$UPDATE users SET email_hash = repeat('5b', 32) WHERE id = '01940000-0000-7000-8000-000000000002'$q$,
    'chk_users_email_whole');

SELECT pg_temp.expect_error('users: something too short to be encrypted',
    $q$UPDATE users SET email_hash = repeat('5b', 32), email_encrypted = convert_to('asha@example.com', 'UTF8')
       WHERE id = '01940000-0000-7000-8000-000000000002'$q$,
    'chk_users_email_encrypted_len');

SELECT pg_temp.expect_true('users: no address is fine, for any number of accounts',
    (SELECT count(*) > 1 FROM users WHERE email_hash IS NULL AND deleted_at IS NULL));

SELECT pg_temp.expect_true('users: the readable column of V1 is gone',
    (SELECT count(*) = 0 FROM information_schema.columns
     WHERE table_schema = current_schema() AND table_name = 'users' AND column_name = 'email'));

\warn ''
\warn '== V5: the generation of the logins ========================================='

SELECT pg_temp.expect_true('users: existing accounts start with generation 0, nobody is logged out by V5',
    (SELECT bool_and(session_generation = 0 AND sessions_ended_at IS NULL) FROM users));

SELECT pg_temp.expect_error('users: a negative generation',
    $q$UPDATE users SET session_generation = -1 WHERE id = '01940000-0000-7000-8000-000000000002'$q$,
    'chk_users_session_generation');
