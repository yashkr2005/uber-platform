-- The login of the backups (infra/postgres/backup.sh). The compose service db-roles runs this
-- on every `make up`; it is safe to repeat.
--
-- REPLICATION lets it copy the whole database, so its password is as valuable as the
-- database itself. Besides that it may only note in the table backups (V9) what it has done.
\set ON_ERROR_STOP on
\getenv backup_password BACKUP_DB_PASSWORD

SELECT 'CREATE ROLE uber_backup'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'uber_backup') \gexec

ALTER ROLE uber_backup WITH LOGIN REPLICATION NOSUPERUSER NOCREATEDB NOCREATEROLE
    CONNECTION LIMIT 5 PASSWORD :'backup_password';
