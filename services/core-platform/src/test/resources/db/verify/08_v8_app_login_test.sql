-- =============================================================================
-- V8 guardrail tests: the app's login can do its work and nothing else.
-- Uses the ledger entries of 02 and users ...001 and ...002 of 01.
-- =============================================================================

\warn ''
\warn '== V8: the login of the app =================================================='

-- Every table has a decision. A new one that nobody thought of fails here, not at night.
SELECT pg_temp.expect_true('uber_app: every table is either granted in a migration or named here as not for the app',
    NOT EXISTS (SELECT FROM pg_class c
                WHERE c.relnamespace = current_schema()::regnamespace AND c.relkind IN ('r', 'p') AND NOT c.relispartition
                  AND NOT has_table_privilege('uber_app', c.oid, 'SELECT')
                  AND c.relname NOT IN ('flyway_schema_history')));

SELECT pg_temp.expect_true('uber_app: nowhere may it empty a table, add a trigger or refer to it from another one',
    NOT EXISTS (SELECT FROM pg_class c
                WHERE c.relnamespace = current_schema()::regnamespace AND c.relkind IN ('r', 'p')
                  AND has_table_privilege('uber_app', c.oid, 'TRUNCATE, TRIGGER, REFERENCES')));

SELECT pg_temp.expect_true('uber_app: owns nothing, may not create anything, is no superuser',
    NOT EXISTS (SELECT FROM pg_class WHERE relowner = 'uber_app'::regrole)
        AND NOT has_schema_privilege('uber_app', current_schema()::text, 'CREATE')
        AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'uber_app'
                                               AND (rolsuper OR rolcreaterole OR rolcreatedb OR rolbypassrls OR rolreplication)));

SELECT pg_temp.expect_true('uber_app: only the function without arguments creates partitions',
    has_function_privilege('uber_app', 'ensure_trip_partitions()', 'EXECUTE')
        AND NOT has_function_privilege('uber_app', 'ensure_monthly_partitions(regclass, date, integer)', 'EXECUTE'));

-- From here on as the app itself (which also has to reach the helpers of 00).
DO $$ BEGIN EXECUTE format('GRANT USAGE ON SCHEMA %s TO uber_app', pg_my_temp_schema()::regnamespace); END $$;
SELECT set_config('verify.month', to_char(now() AT TIME ZONE 'UTC' + interval '3 months', '"trips_"YYYY_MM'), true);
DO $$ BEGIN EXECUTE format('DROP TABLE %I', current_setting('verify.month')); END $$;
SET LOCAL ROLE uber_app;

SELECT pg_temp.expect_error('uber_app: no table is dropped', 'DROP TABLE trip_ratings', 'must be owner');
SELECT pg_temp.expect_error('uber_app: no table is changed', 'ALTER TABLE users ADD COLUMN x int', 'must be owner');
SELECT pg_temp.expect_error('uber_app: the ledger''s trigger cannot be switched off',
    'ALTER TABLE ledger_entries DISABLE TRIGGER ALL', 'must be owner');
SELECT pg_temp.expect_error('uber_app: a ledger entry cannot be changed',
    'UPDATE ledger_entries SET amount_minor_units = 1', 'permission denied for table ledger_entries');
SELECT pg_temp.expect_error('uber_app: nor deleted', 'DELETE FROM ledger_transactions', 'permission denied for table ledger_transactions');
SELECT pg_temp.expect_error('uber_app: what an admin did stays written',
    'DELETE FROM admin_audit_log', 'permission denied for table admin_audit_log');
SELECT pg_temp.expect_error('uber_app: a person is not deleted', 'DELETE FROM users', 'permission denied for table users');
SELECT pg_temp.expect_error('uber_app: a trip is not deleted', 'DELETE FROM trips', 'permission denied for table trips');
SELECT pg_temp.expect_error('uber_app: a rating is not changed afterwards',
    'UPDATE trip_ratings SET stars = 5', 'permission denied for table trip_ratings');
SELECT pg_temp.expect_error('uber_app: the fingerprint of a key is not replaced',
    'UPDATE key_fingerprints SET fingerprint = repeat(''0'', 64)', 'permission denied for table key_fingerprints');

SELECT pg_temp.expect_true('uber_app: the daily job creates the month that is missing', ensure_trip_partitions() = 1);
SELECT pg_temp.expect_true('uber_app: it reads the trips through "trips"', (SELECT count(*) >= 0 FROM trips));
RESET ROLE;
SELECT pg_temp.expect_true('and it is there again', to_regclass(current_setting('verify.month')) IS NOT NULL);

\warn ''
\warn '== V8: keys =================================================================='

SELECT pg_temp.expect_error('key_fingerprints: only a real fingerprint',
    $q$INSERT INTO key_fingerprints (name, fingerprint) VALUES ('phone-pepper', 'the key itself')$q$, 'chk_key_fingerprints_fingerprint');
SELECT pg_temp.expect_true('users: "is anybody left with another key?" uses its index',
    pg_temp.plan_of('SELECT id FROM users WHERE pii_key_version < 2 LIMIT 200') LIKE '%idx_users_pii_key_version%');
