-- The login core-platform works with (compose service db-roles, on every start; safe to
-- repeat). What it may do is in the migrations (V8): read and write rows, but neither
-- change the schema nor edit the books. Migrations run as POSTGRES_USER, on their own,
-- so a leaked password of the app cannot drop a table or rewrite the ledger.
\set ON_ERROR_STOP on
\getenv app_password APP_DB_PASSWORD

SELECT 'CREATE ROLE uber_app'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'uber_app') \gexec

ALTER ROLE uber_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
    PASSWORD :'app_password';
-- The app gives up on an answer after 10 s; the query behind it must not go on for hours,
-- and a transaction somebody forgot must not keep its locks.
ALTER ROLE uber_app SET statement_timeout = '15s';
ALTER ROLE uber_app SET idle_in_transaction_session_timeout = '30s';
