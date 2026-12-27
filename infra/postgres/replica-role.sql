-- The login of the read replica (infra/postgres/start-replica.sh). The compose service
-- monitor-role runs this on every `make up`; it is safe to repeat.
--
-- REPLICATION lets it copy the whole database, so its password is as valuable as the
-- database itself. It cannot be used for anything else: no table, no other right.
\set ON_ERROR_STOP on
\getenv replication_password REPLICATION_PASSWORD

SELECT 'CREATE ROLE uber_replica'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'uber_replica') \gexec

ALTER ROLE uber_replica WITH LOGIN REPLICATION NOSUPERUSER NOCREATEDB NOCREATEROLE
    CONNECTION LIMIT 5 PASSWORD :'replication_password';
