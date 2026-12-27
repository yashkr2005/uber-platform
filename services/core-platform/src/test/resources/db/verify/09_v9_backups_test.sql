-- =============================================================================
-- V9 guardrail tests: the list of the backups can be trusted.
-- =============================================================================

\warn ''
\warn '== V9: backups ==============================================================='

SELECT pg_temp.expect_error('backups: the name is a time', $q$INSERT INTO backups (name, size_bytes) VALUES ('yesterday', 1)$q$, 'chk_backups_name');
SELECT pg_temp.expect_error('backups: an empty one is none', $q$INSERT INTO backups (name, size_bytes) VALUES ('20261227T031502Z', 0)$q$, 'chk_backups_size');

-- As the backup service itself.
DO $$ BEGIN EXECUTE format('GRANT USAGE ON SCHEMA %s TO uber_backup', pg_my_temp_schema()::regnamespace); END $$;
SET LOCAL ROLE uber_backup;
INSERT INTO backups (name, size_bytes) VALUES ('20261227T031502Z', 5000000);
UPDATE backups SET restored_at = now() WHERE name = '20261227T031502Z';
SELECT pg_temp.expect_error('uber_backup: a copy is not made younger than it is',
    'UPDATE backups SET finished_at = now()', 'permission denied for table backups');
SELECT pg_temp.expect_error('uber_backup: nor forgotten', 'DELETE FROM backups', 'permission denied for table backups');
SELECT pg_temp.expect_error('uber_backup: it reads no other table', 'SELECT * FROM users', 'permission denied for table users');
RESET ROLE;

SELECT pg_temp.expect_error('backups: not restored before it was taken',
    $q$UPDATE backups SET restored_at = finished_at - interval '1 second'$q$, 'chk_backups_restored');

SET LOCAL ROLE uber_app;
SELECT pg_temp.expect_true('uber_app: sees how old the newest backup is', (SELECT count(*) = 1 FROM backups));
SELECT pg_temp.expect_error('uber_app: but cannot claim that there is one',
    $q$INSERT INTO backups (name, size_bytes) VALUES ('20261228T031502Z', 1)$q$, 'permission denied for table backups');
RESET ROLE;
