-- =============================================================================
-- V3: driver onboarding (KYC decisions) and the admin audit log.
--
--   1. drivers: the reason of a refusal, indexes for the review queue and for
--      "who is on duty", and plates and licences that a refused application
--      no longer blocks.
--   2. admin_audit_log: who decided what about whom, append-only.
--
-- The index changes lock `drivers` while they run. That is fine here: until
-- this version nobody could sign up as a driver, so the table is empty. On a
-- large table they would be CREATE INDEX CONCURRENTLY in a migration of their own.
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. drivers
-- -----------------------------------------------------------------------------

-- Shown to the driver ("the photo of the licence is not readable").
ALTER TABLE drivers
    ADD COLUMN kyc_reason varchar(500);

-- A refusal always says why, and an old reason never outlives the refusal.
ALTER TABLE drivers
    ADD CONSTRAINT chk_drivers_refusal_has_reason
        CHECK ((kyc_status IN ('REJECTED', 'SUSPENDED')) = (kyc_reason IS NOT NULL)),
    ADD CONSTRAINT chk_drivers_kyc_reason_not_blank
        CHECK (length(btrim(kyc_reason)) > 0);

-- One live account per car and per licence. V1 counted refused applications
-- too: a stranger who signed up with your number plate and was refused would
-- have kept you out for ever. Suspended drivers still count: a new account
-- must not get around a suspension.
DROP INDEX uq_drivers_vehicle_plate;
CREATE UNIQUE INDEX uq_drivers_vehicle_plate
    ON drivers (vehicle_plate)
    WHERE kyc_status <> 'REJECTED';

DROP INDEX uq_drivers_license_number_hash;
CREATE UNIQUE INDEX uq_drivers_license_number_hash
    ON drivers (license_number_hash)
    WHERE kyc_status <> 'REJECTED';

-- The review queue of a city, oldest first, page by page:
--   WHERE city_id = ? AND kyc_status IN ('PENDING','UNDER_REVIEW') AND driver_id > ?
--   ORDER BY driver_id LIMIT 50
-- driver_id is a UUIDv7, so its order is the order of sign-up. A page starts
-- after the last ID of the previous one: page 1000 costs as much as page 1.
DROP INDEX idx_drivers_kyc_queue;
CREATE INDEX idx_drivers_kyc_queue
    ON drivers (city_id, driver_id)
    WHERE kyc_status IN ('PENDING', 'UNDER_REVIEW');

-- Everybody on duty, page by page, for the job that keeps their
-- "driver:online" keys in Redis alive. Only drivers on duty are in the index.
CREATE INDEX idx_drivers_on_duty
    ON drivers (driver_id)
    WHERE current_status <> 'OFFLINE';

COMMENT ON COLUMN drivers.kyc_reason IS 'Why the application was refused or the driver suspended; shown to the driver.';


-- -----------------------------------------------------------------------------
-- 2. admin_audit_log
--
-- One row per decision of an admin, written in the SAME transaction as the
-- change: no change without a trace, and no trace of a change that failed.
-- -----------------------------------------------------------------------------
CREATE TABLE admin_audit_log
(
    audit_id     uuid         NOT NULL DEFAULT uuid_generate_v7(),   -- its order is the order of time

    -- NULL: a command run on the server itself (the first admin has no creator).
    admin_id     uuid,
    action       varchar(40)  NOT NULL,     -- e.g. 'DRIVER_SUSPEND'
    target_type  varchar(20)  NOT NULL,     -- e.g. 'DRIVER'
    target_id    uuid         NOT NULL,
    -- What changed and why. Never personal data: this table is kept for years.
    details      jsonb        NOT NULL DEFAULT '{}'::jsonb,
    -- Finds the log lines of the same request (X-Request-Id).
    request_id   varchar(64),
    created_at   timestamptz  NOT NULL DEFAULT now(),

    CONSTRAINT pk_admin_audit_log PRIMARY KEY (audit_id),
    CONSTRAINT fk_admin_audit_log_admin FOREIGN KEY (admin_id) REFERENCES users (id) ON DELETE RESTRICT,
    CONSTRAINT chk_admin_audit_log_action CHECK (action ~ '^[A-Z][A-Z_]{1,39}$'),
    CONSTRAINT chk_admin_audit_log_target_type CHECK (target_type ~ '^[A-Z][A-Z_]{1,19}$'),
    CONSTRAINT chk_admin_audit_log_details_object CHECK (jsonb_typeof(details) = 'object')
);

-- "What happened to this driver?" and "What did this admin do?", newest first.
CREATE INDEX idx_admin_audit_log_target
    ON admin_audit_log (target_id, audit_id DESC);
CREATE INDEX idx_admin_audit_log_admin
    ON admin_audit_log (admin_id, audit_id DESC);

-- Append-only for everyone, including the table's owner and ad-hoc sessions:
-- an admin who did something wrong must not be able to tidy up afterwards.
CREATE FUNCTION audit_log_reject_mutation()
    RETURNS trigger
    LANGUAGE plpgsql
AS
$$
BEGIN
    RAISE EXCEPTION '% is append-only: % is not allowed', TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'insufficient_privilege';
END;
$$;

CREATE TRIGGER trg_admin_audit_log_immutable
    BEFORE UPDATE OR DELETE ON admin_audit_log
    FOR EACH ROW
EXECUTE FUNCTION audit_log_reject_mutation();

CREATE TRIGGER trg_admin_audit_log_no_truncate
    BEFORE TRUNCATE ON admin_audit_log
    FOR EACH STATEMENT
EXECUTE FUNCTION audit_log_reject_mutation();

COMMENT ON TABLE admin_audit_log IS 'Append-only: every decision of an admin, written in the transaction of the change.';
COMMENT ON COLUMN admin_audit_log.admin_id IS 'NULL: a command run on the server, not an admin account.';
