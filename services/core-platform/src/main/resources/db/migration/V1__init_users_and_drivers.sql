-- =============================================================================
-- V1__init_users_and_drivers.sql
--
-- Core identity (users), driver profiles (drivers), an RFC 9562 UUIDv7
-- generator and database-level business guardrails.
--
-- Conventions used in every migration of this service:
--   * Constraint / index names : pk_<t>, fk_<t>_<col>, uq_<t>_<cols>,
--                                chk_<t>_<rule>, idx_<t>_<purpose>
--   * Enumerations             : VARCHAR + CHECK (not CREATE TYPE ... ENUM),
--                                so new values are a cheap constraint swap.
--   * Time                     : TIMESTAMPTZ only (stored as UTC).
--   * Migrations are immutable once merged: never edit, always add V<n+1>.
-- =============================================================================


-- -----------------------------------------------------------------------------
-- 1. uuid_generate_v7(): RFC 9562 time-ordered UUIDs
--
-- WHY: PostgreSQL 16 only ships gen_random_uuid() (UUIDv4). Random keys land
--      on random B-tree leaf pages -> page splits, bloated indexes, cache
--      misses. UUIDv7 starts with a 48-bit Unix-millisecond timestamp, so new
--      keys append at the right edge of the index.
--
-- LAYOUT (RFC 9562 sec. 5.7, "Method 3" sub-millisecond precision, the same
-- approach PostgreSQL 18's native uuidv7() takes):
--
--   bytes 0-5  : unix_ts_ms               (48 bits)
--   byte  6    : 0111 | sub_ms[11:8]      (version 7 + 4 bits of sub-ms)
--   byte  7    : sub_ms[7:0]              (8 more bits of sub-ms)
--   byte  8    : 10   | random            (RFC variant)
--   bytes 9-15 : random
--
--   sub_ms = microseconds-within-the-millisecond scaled to 12 bits. This makes
--   IDs generated in the same millisecond (but different microseconds) still
--   sort in creation order, which a "timestamp + all random" version does not.
--
-- UPGRADE PATH: on PostgreSQL 18+, replace the body with `SELECT uuidv7()`.
-- Spring Boot will also generate UUIDv7 in-process (Day 4) so inserts need no
-- DB round-trip for the key; this DEFAULT covers ops scripts and manual SQL.
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION uuid_generate_v7()
    RETURNS uuid
    LANGUAGE plpgsql
    VOLATILE        -- must NOT be cached: every call has to return a new value
    PARALLEL SAFE   -- only uses clock_timestamp()/gen_random_uuid(), both safe
AS
$$
DECLARE
    -- clock_timestamp() (not now()) so every row in one transaction gets its
    -- own time; now() is frozen at transaction start.
    v_epoch_us bigint := floor(extract(epoch FROM clock_timestamp()) * 1000000)::bigint;
    v_epoch_ms bigint := v_epoch_us / 1000;
    v_sub_ms   int    := ((v_epoch_us % 1000) * 4096 / 1000)::int;  -- 0..4095
    v_bytes    bytea  := uuid_send(gen_random_uuid());              -- 16 CSPRNG bytes
BEGIN
    -- int8send() -> 8 big-endian bytes; bytes 3..8 are the low 48 bits.
    v_bytes := overlay(v_bytes PLACING substring(int8send(v_epoch_ms) FROM 3) FROM 1 FOR 6);

    -- Version nibble (0x70) + top 4 bits of sub-ms, then the low 8 bits.
    v_bytes := set_byte(v_bytes, 6, 112 | (v_sub_ms >> 8));
    v_bytes := set_byte(v_bytes, 7, v_sub_ms & 255);

    -- Variant: keep the low 6 random bits (& 0x3F), force top bits to 10 (| 0x80).
    v_bytes := set_byte(v_bytes, 8, (get_byte(v_bytes, 8) & 63) | 128);

    RETURN encode(v_bytes, 'hex')::uuid;
END;
$$;

COMMENT ON FUNCTION uuid_generate_v7() IS
    'RFC 9562 UUIDv7 with 12-bit sub-millisecond precision. Replace with native uuidv7() on PostgreSQL 18+.';


-- -----------------------------------------------------------------------------
-- 2. trigger_set_updated_at(): reusable BEFORE UPDATE trigger
--
-- WHY: application code is not the only writer (ops scripts, hotfix SQL,
--      future services). The database keeps updated_at truthful for all of them.
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION trigger_set_updated_at()
    RETURNS trigger
    LANGUAGE plpgsql
AS
$$
BEGIN
    NEW.updated_at := now();
    RETURN NEW;
END;
$$;

COMMENT ON FUNCTION trigger_set_updated_at() IS
    'BEFORE UPDATE row trigger: stamps updated_at on every modification.';


-- -----------------------------------------------------------------------------
-- 3. users: one identity table for riders, drivers and admins
-- -----------------------------------------------------------------------------
CREATE TABLE users
(
    id              uuid         NOT NULL DEFAULT uuid_generate_v7(),

    role            varchar(20)  NOT NULL,

    -- PII: HMAC-SHA256(pepper, E.164 phone) as 64 lowercase hex chars.
    -- Must be KEYED (HMAC with a secret pepper held in the app's secret store),
    -- not a plain SHA-256: there are only ~10^10 phone numbers, so an unkeyed
    -- hash is reversible by brute force in minutes.
    phone_hash      varchar(64)  NOT NULL,

    -- PII: AES-256-GCM ciphertext (nonce || ciphertext || tag) of the E.164
    -- phone, encrypted by the application. Decrypted only by the comms
    -- service (masked calls / SMS). BYTEA, not TEXT: it is binary data.
    phone_encrypted bytea        NOT NULL,

    -- Which data-encryption key produced phone_encrypted. Allows key rotation:
    -- re-encrypt rows lazily or in a backfill without a schema change.
    pii_key_version smallint     NOT NULL DEFAULT 1,

    email           varchar(254),               -- RFC 5321 maximum length
    full_name       varchar(120) NOT NULL,

    -- Argon2id (preferred) or bcrypt PHC string. Never plaintext.
    password_hash   varchar(255) NOT NULL,

    -- Cell-based architecture anchor (e.g. 'BLR', 'BOM', 'DEL'): regional
    -- sharding, rate-limit policies, analytics.
    city_id         varchar(32)  NOT NULL,

    is_active       boolean      NOT NULL DEFAULT true,

    -- Optimistic locking (@Version in JPA): prevents lost updates.
    version         bigint       NOT NULL DEFAULT 0,

    created_at      timestamptz  NOT NULL DEFAULT now(),
    updated_at      timestamptz  NOT NULL DEFAULT now(),

    -- Soft delete: users will be referenced by trip and payment history, so
    -- they are deactivated (deleted_at) rather than hard-deleted.
    deleted_at      timestamptz,

    CONSTRAINT pk_users PRIMARY KEY (id),

    -- Lets child tables prove the *role* of the user they point at (see drivers).
    CONSTRAINT uq_users_id_role UNIQUE (id, role),

    CONSTRAINT chk_users_role
        CHECK (role IN ('RIDER', 'DRIVER', 'ADMIN')),
    CONSTRAINT chk_users_phone_hash_format
        CHECK (phone_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_users_phone_encrypted_len               -- 12B nonce + 16B tag minimum
        CHECK (octet_length(phone_encrypted) >= 28),
    CONSTRAINT chk_users_pii_key_version
        CHECK (pii_key_version > 0),
    CONSTRAINT chk_users_email_format                      -- sanity check, not RFC-complete
        CHECK (email IS NULL OR email ~ '^[^@\s]+@[^@\s]+\.[^@\s]+$'),
    CONSTRAINT chk_users_full_name_not_blank
        CHECK (length(btrim(full_name)) > 0),
    CONSTRAINT chk_users_city_id_format
        CHECK (city_id ~ '^[A-Z][A-Z0-9_]{1,31}$'),
    CONSTRAINT chk_users_version
        CHECK (version >= 0),
    CONSTRAINT chk_users_deleted_after_created
        CHECK (deleted_at IS NULL OR deleted_at >= created_at)
);

CREATE TRIGGER trg_users_set_updated_at
    BEFORE UPDATE ON users
    FOR EACH ROW
EXECUTE FUNCTION trigger_set_updated_at();

-- Unique phone among *live* accounts; a soft-deleted user can re-register.
CREATE UNIQUE INDEX uq_users_phone_hash_live
    ON users (phone_hash)
    WHERE deleted_at IS NULL;

-- Case-insensitive unique email among live accounts (email is optional).
CREATE UNIQUE INDEX uq_users_email_live
    ON users (lower(email))
    WHERE email IS NOT NULL AND deleted_at IS NULL;

COMMENT ON TABLE users IS 'Shared identity for riders, drivers and admins. Soft-deleted via deleted_at.';
COMMENT ON COLUMN users.phone_hash IS 'HMAC-SHA256(pepper, E.164 phone), lowercase hex. Used for lookups and uniqueness.';
COMMENT ON COLUMN users.phone_encrypted IS 'AES-256-GCM(nonce||ciphertext||tag) of E.164 phone. Decrypt only in comms service.';
COMMENT ON COLUMN users.pii_key_version IS 'Version of the data-encryption key used for phone_encrypted (key rotation).';
COMMENT ON COLUMN users.version IS 'Optimistic-lock counter (JPA @Version).';


-- -----------------------------------------------------------------------------
-- 4. drivers: 1:1 extension of users for driver-only data
--
-- WHY a separate table: riders outnumber drivers ~20:1. Keeping KYC, vehicle
--      and dispatch columns here avoids mostly-NULL columns in users and keeps
--      the auth rows small and hot in shared_buffers.
-- -----------------------------------------------------------------------------
CREATE TABLE drivers
(
    -- Shared primary key = strict 1:1 with users.
    driver_id           uuid         NOT NULL,

    -- Constant column that exists only so the composite FK below can prove
    -- the referenced user really has role = 'DRIVER'. Without it, a bug could
    -- attach a driver profile to a RIDER or ADMIN account.
    user_role           varchar(20)  NOT NULL DEFAULT 'DRIVER',

    -- Deliberately denormalized from users.city_id so dispatch / KYC queries
    -- filter by city without joining users. The application updates both in
    -- one transaction when a driver relocates.
    city_id             varchar(32)  NOT NULL,

    kyc_status          varchar(20)  NOT NULL DEFAULT 'PENDING',
    current_status      varchar(20)  NOT NULL DEFAULT 'OFFLINE',
    vehicle_tier        varchar(20)  NOT NULL,

    -- Stored NORMALIZED by the app: upper-case, no spaces or dashes
    -- ("ka-01 ab 1234" -> "KA01AB1234"). The CHECK enforces it, so the unique
    -- index cannot be bypassed with formatting variations.
    vehicle_plate       varchar(15)  NOT NULL,
    vehicle_model       varchar(80)  NOT NULL,

    -- HMAC-SHA256(pepper, normalized licence number): blocks one licence
    -- being onboarded on several accounts without storing the raw number.
    license_number_hash varchar(64)  NOT NULL,

    -- NUMERIC (exact decimal), never FLOAT.
    rating_avg          numeric(3, 2) NOT NULL DEFAULT 5.00,
    total_trips         integer      NOT NULL DEFAULT 0,

    -- Optimistic lock: "Go offline" tap vs. dispatch assigning ON_TRIP in the
    -- same millisecond -> one of them gets 0 rows updated and retries.
    version             bigint       NOT NULL DEFAULT 0,

    created_at          timestamptz  NOT NULL DEFAULT now(),
    updated_at          timestamptz  NOT NULL DEFAULT now(),

    CONSTRAINT pk_drivers PRIMARY KEY (driver_id),

    -- ON DELETE RESTRICT: a driver with history can never be removed by
    -- cascading from users. ON UPDATE RESTRICT: a user's role cannot be changed
    -- away from DRIVER while a driver profile exists.
    CONSTRAINT fk_drivers_user
        FOREIGN KEY (driver_id, user_role) REFERENCES users (id, role)
            ON UPDATE RESTRICT ON DELETE RESTRICT,

    CONSTRAINT chk_drivers_user_role
        CHECK (user_role = 'DRIVER'),
    CONSTRAINT chk_drivers_city_id_format
        CHECK (city_id ~ '^[A-Z][A-Z0-9_]{1,31}$'),
    CONSTRAINT chk_drivers_kyc_status
        CHECK (kyc_status IN ('PENDING', 'UNDER_REVIEW', 'APPROVED', 'REJECTED', 'SUSPENDED')),
    CONSTRAINT chk_drivers_current_status
        CHECK (current_status IN ('OFFLINE', 'AVAILABLE', 'ON_TRIP')),
    CONSTRAINT chk_drivers_vehicle_tier
        CHECK (vehicle_tier IN ('AUTO', 'MINI', 'SEDAN', 'XL', 'PREMIER')),
    CONSTRAINT chk_drivers_vehicle_plate_normalized
        CHECK (vehicle_plate ~ '^[A-Z0-9]{4,15}$'),
    CONSTRAINT chk_drivers_license_hash_format
        CHECK (license_number_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_drivers_rating
        CHECK (rating_avg BETWEEN 1.00 AND 5.00),
    CONSTRAINT chk_drivers_total_trips
        CHECK (total_trips >= 0),
    CONSTRAINT chk_drivers_version
        CHECK (version >= 0),

    -- HARD BUSINESS GUARDRAIL: whatever the API, admin tool or script does,
    -- PostgreSQL refuses to put an unverified or suspended driver online.
    CONSTRAINT chk_drivers_online_requires_kyc
        CHECK (current_status = 'OFFLINE' OR kyc_status = 'APPROVED')
);

CREATE TRIGGER trg_drivers_set_updated_at
    BEFORE UPDATE ON drivers
    FOR EACH ROW
EXECUTE FUNCTION trigger_set_updated_at();

-- One account per car and per licence (fraud prevention).
CREATE UNIQUE INDEX uq_drivers_vehicle_plate
    ON drivers (vehicle_plate);

CREATE UNIQUE INDEX uq_drivers_license_number_hash
    ON drivers (license_number_hash);

-- Partial index for dispatch reconciliation: only AVAILABLE drivers (a small
-- fraction of all registered drivers), so it stays tiny and RAM-resident.
-- (The CHECK above already guarantees AVAILABLE => APPROVED.)
-- Live matching itself runs on Redis H3 sets (Day 24); this index serves the
-- Postgres-side reconciliation and ops queries.
CREATE INDEX idx_drivers_available_by_city_tier
    ON drivers (city_id, vehicle_tier)
    WHERE current_status = 'AVAILABLE';

-- Partial index for the ops KYC review queue, oldest first per city.
CREATE INDEX idx_drivers_kyc_queue
    ON drivers (city_id, created_at)
    WHERE kyc_status IN ('PENDING', 'UNDER_REVIEW');

COMMENT ON TABLE drivers IS '1:1 driver profile extending users (role must be DRIVER).';
COMMENT ON COLUMN drivers.user_role IS 'Always DRIVER; part of composite FK proving the user''s role.';
COMMENT ON COLUMN drivers.city_id IS 'Denormalized copy of users.city_id for join-free dispatch/KYC queries.';
COMMENT ON COLUMN drivers.vehicle_plate IS 'Normalized: upper-case A-Z0-9 only, no separators.';
COMMENT ON COLUMN drivers.license_number_hash IS 'HMAC-SHA256(pepper, normalized licence number), lowercase hex.';
COMMENT ON CONSTRAINT chk_drivers_online_requires_kyc ON drivers IS
    'Only KYC-APPROVED drivers may be AVAILABLE or ON_TRIP.';
