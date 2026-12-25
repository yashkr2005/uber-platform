-- The read-only login the monitoring exporters use (compose service
-- monitor-role runs this on every `make up`; it is safe to repeat).
--
-- pg_monitor lets it read statistics views (connections, locks, query counts)
-- but no table: a leaked monitoring password exposes no user, trip or payment.
-- Not a Flyway migration: roles belong to the whole Postgres server, and the
-- password must never be written into a migration file.
\set ON_ERROR_STOP on
\getenv monitor_password MONITOR_DB_PASSWORD

SELECT 'CREATE ROLE uber_monitor'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'uber_monitor') \gexec

ALTER ROLE uber_monitor WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION
    CONNECTION LIMIT 5 PASSWORD :'monitor_password';
-- A stuck statistics query must not add load to a database already in trouble.
ALTER ROLE uber_monitor SET statement_timeout = '5s';
ALTER ROLE uber_monitor SET default_transaction_read_only = on;
GRANT pg_monitor TO uber_monitor;
