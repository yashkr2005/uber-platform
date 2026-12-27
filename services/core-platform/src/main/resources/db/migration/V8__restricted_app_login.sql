-- =============================================================================
-- V8: what the app may do in the database, and which keys it works with.
--
--   1. rights of uber_app : the login of core-platform. It reads and writes rows, and
--                           nothing else.
--   2. key_fingerprints   : notices a wrong key before it does harm.
--
-- Until now the app logged in as the owner of all tables. Whoever got that password
-- could drop a table, or switch off the trigger that protects the ledger and rewrite
-- the books. Migrations go on as the owner, on their own.
--
-- Only adds: the version before this one keeps running next to it.
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. uber_app
--
-- A role without a password cannot log in: that is set outside of the migrations
-- (infra/postgres/app-role.sql), because a password does not belong in a file.
--
-- Every table is named, with only what the code does. A new table without a line here
-- cannot be used by the app, and the test of this migration fails.
-- -----------------------------------------------------------------------------
DO
$$
BEGIN
    CREATE ROLE uber_app NOLOGIN;
EXCEPTION
    WHEN duplicate_object THEN NULL;   -- app-role.sql was faster
END
$$;

-- People are never deleted: their data is overwritten (Day 21).
GRANT SELECT, INSERT, UPDATE ON users, drivers TO uber_app;

-- Trips stay for the books. The months are reached through "trips" only.
GRANT SELECT, INSERT, UPDATE ON trips TO uber_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON active_trips TO uber_app;
-- (SELECT ... FOR UPDATE needs the right to change something.)
GRANT SELECT, INSERT, UPDATE, DELETE ON booking_requests, tracking_stops, leases, outbox_events TO uber_app;

-- What is written here is final. The triggers of V2 and V3 say so too, but the owner of
-- a table can switch off its triggers.
GRANT SELECT, INSERT ON ledger_transactions, ledger_entries, admin_audit_log TO uber_app;

GRANT SELECT, INSERT, UPDATE ON payments, payment_orders TO uber_app;
GRANT SELECT, INSERT, DELETE ON payment_webhooks, payment_statements TO uber_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON reconciliations TO uber_app;
GRANT SELECT, INSERT ON reconciliation_differences TO uber_app;   -- deleted together with its reconciliation

GRANT SELECT, INSERT ON trip_ratings TO uber_app;
GRANT SELECT, INSERT, UPDATE ON rating_totals TO uber_app;
GRANT SELECT, INSERT, UPDATE ON safety_cases TO uber_app;

-- The daily job creates the months of "trips" that are missing. It may do exactly that:
-- SECURITY DEFINER runs with the rights of the owner, so this function takes no arguments
-- and looks for names only where nobody else can put any.
-- (With the name of the schema put in, because the tests of the migrations use another one.)
DO
$$
BEGIN
    EXECUTE format('GRANT USAGE ON SCHEMA %I TO uber_app', current_schema());

    -- To see at its start whether the schema is the one it was built for.
    IF to_regclass('flyway_schema_history') IS NOT NULL THEN
        GRANT SELECT ON flyway_schema_history TO uber_app;
    END IF;

    EXECUTE format($f$
        CREATE FUNCTION ensure_trip_partitions()
            RETURNS integer
            LANGUAGE sql
            SECURITY DEFINER
            SET search_path = pg_catalog, %1$I, pg_temp
        AS
        $body$
        SELECT ensure_monthly_partitions('trips'::regclass);
        $body$;
    $f$, current_schema());
END
$$;

COMMENT ON FUNCTION ensure_trip_partitions() IS
    'Creates missing monthly partitions of trips, 3 months ahead, for a login that may not create tables.';

REVOKE ALL ON FUNCTION ensure_trip_partitions() FROM PUBLIC;
REVOKE ALL ON FUNCTION ensure_monthly_partitions(regclass, date, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION ensure_trip_partitions() TO uber_app;

-- -----------------------------------------------------------------------------
-- 2. key_fingerprints
--
-- With a wrong key for phone numbers the app would start and look healthy, and then every
-- login would fail and everybody could sign up a second time. So the first start writes down
-- a fingerprint of each such key, and every later start compares. It is calculated with the
-- key and tells nothing about it.
-- -----------------------------------------------------------------------------
CREATE TABLE key_fingerprints
(
    name          varchar(40) NOT NULL,
    fingerprint   char(64)    NOT NULL,
    first_used_at timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT pk_key_fingerprints PRIMARY KEY (name),
    CONSTRAINT chk_key_fingerprints_name CHECK (name ~ '^[a-z0-9-]+$'),
    CONSTRAINT chk_key_fingerprints_fingerprint CHECK (fingerprint ~ '^[0-9a-f]{64}$')
);

COMMENT ON TABLE key_fingerprints IS 'Which key belongs to this data (KeyFingerprints): a start with another one is refused.';

GRANT SELECT, INSERT ON key_fingerprints TO uber_app;

-- For the job that encrypts everything again after a change of the key (PiiReencryption):
-- it asks every minute whether something is left, and that must not read all users.
CREATE INDEX idx_users_pii_key_version
    ON users (pii_key_version, id);
