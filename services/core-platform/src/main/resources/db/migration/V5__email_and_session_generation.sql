-- =============================================================================
-- V5: e-mail addresses, and logins that can be ended at once.
--
--   1. users.email      : was planned as readable text and never used. It goes; an
--                         address is stored like a phone number instead: a keyed
--                         hash to find it, a ciphertext to write to it.
--   2. session_generation: every login belongs to a generation. Raising the number
--                         ends all logins of a user, on every phone.
--
-- Adding these columns does not rewrite the table (NULL or a constant default).
-- The indexes lock users for writes while they are built. That is a second for a
-- million users; with far more, build them CONCURRENTLY in a migration of their own.
-- =============================================================================

DO
$$
BEGIN
    PERFORM set_config('lock_timeout', '5s', true);   -- better fail than queue every login behind this
    IF EXISTS (SELECT 1 FROM users WHERE email IS NOT NULL) THEN
        RAISE EXCEPTION 'users.email is in use: move the addresses to email_hash and email_encrypted first';
    END IF;
END
$$;

-- The index uq_users_email_live and the check chk_users_email_format go with it.
ALTER TABLE users
    DROP COLUMN email;

ALTER TABLE users
    ADD COLUMN email_hash         varchar(64),
    ADD COLUMN email_encrypted    bytea,
    ADD COLUMN session_generation bigint NOT NULL DEFAULT 0,
    ADD COLUMN sessions_ended_at  timestamptz,
    ADD CONSTRAINT chk_users_email_hash_format
        CHECK (email_hash ~ '^[0-9a-f]{64}$'),
    ADD CONSTRAINT chk_users_email_encrypted_len           -- 12B nonce + 16B tag minimum
        CHECK (octet_length(email_encrypted) > 28),
    ADD CONSTRAINT chk_users_email_whole                   -- both or neither
        CHECK ((email_hash IS NULL) = (email_encrypted IS NULL)),
    ADD CONSTRAINT chk_users_session_generation
        CHECK (session_generation >= 0);

-- One live account per address, like the phone number. Deleting an account frees both.
CREATE UNIQUE INDEX uq_users_email_hash_live
    ON users (email_hash) WHERE deleted_at IS NULL AND email_hash IS NOT NULL;

-- "Whose logins ended in the last minutes?": what Redis must know again after a restart.
CREATE INDEX idx_users_sessions_ended
    ON users (sessions_ended_at) WHERE sessions_ended_at IS NOT NULL;

COMMENT ON COLUMN users.email_hash IS 'HMAC-SHA256(pepper, address) as 64 hex characters; NULL: no address given.';
COMMENT ON COLUMN users.email_encrypted IS 'AES-256-GCM (nonce || ciphertext || tag) of the address, bound to the user ID.';
COMMENT ON COLUMN users.session_generation IS 'A token of an older generation is refused. Raised by a new password, "log out everywhere", a ban, a deletion.';
