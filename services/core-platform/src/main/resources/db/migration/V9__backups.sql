-- =============================================================================
-- V9: which backups there are, and which of them have been restored.
--
-- Written by the backup service (infra/postgres/backup.sh). core-platform reads it and tells
-- Prometheus how old the newest one is: a backup that has quietly stopped is noticed the
-- next day and not on the day it is needed.
--
-- Only adds: the version before this one keeps running next to it.
-- =============================================================================
CREATE TABLE backups
(
    name        varchar(20) NOT NULL,                  -- when it was complete: 20261227T031502Z
    finished_at timestamptz NOT NULL DEFAULT now(),
    size_bytes  bigint      NOT NULL,
    -- Unpacked into an empty database, brought up to the newest change, and the books added up.
    restored_at timestamptz,

    CONSTRAINT pk_backups PRIMARY KEY (name),
    CONSTRAINT chk_backups_name CHECK (name ~ '^\d{8}T\d{6}Z$'),
    CONSTRAINT chk_backups_size CHECK (size_bytes > 0),
    CONSTRAINT chk_backups_restored CHECK (restored_at >= finished_at)
);

COMMENT ON TABLE backups IS 'Copies of this database. restored_at: a restore of this copy has been tried and its books add up.';

-- A role without a password cannot log in; that is set outside (infra/postgres/backup-role.sql).
DO
$$
BEGIN
    CREATE ROLE uber_backup NOLOGIN;
EXCEPTION
    WHEN duplicate_object THEN NULL;
END
$$;

DO
$$
BEGIN
    EXECUTE format('GRANT USAGE ON SCHEMA %I TO uber_backup', current_schema());
END
$$;

GRANT SELECT, INSERT ON backups TO uber_backup;
GRANT UPDATE (restored_at) ON backups TO uber_backup;
GRANT SELECT ON backups TO uber_app;
