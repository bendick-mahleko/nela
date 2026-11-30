-- One-time set-up of NELA's database on the shared PostgreSQL server (ADR 0004).
-- Run as the PostgreSQL superuser, with generated passwords from NELA's secrets:
--
--   docker exec -i erika-postgres-1 psql -U postgres -v ON_ERROR_STOP=1 \
--     -v nela_owner_password="$NELA_DB_OWNER_PASSWORD" -v nela_app_password="$NELA_DB_APP_PASSWORD" \
--     < create-nela.sql
--
-- Same statements as infra/local/postgres/01-roles.sql. NELA's roles get no CONNECT on ERIKA's
-- database (ERIKA already revokes it from PUBLIC), and ERIKA's roles get none on NELA's.

CREATE ROLE nela_owner LOGIN PASSWORD :'nela_owner_password';
CREATE ROLE nela_app   LOGIN PASSWORD :'nela_app_password'
    NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;

CREATE DATABASE nela OWNER postgres;
REVOKE CONNECT ON DATABASE nela FROM PUBLIC;
GRANT  CONNECT ON DATABASE nela TO nela_owner, nela_app;

\connect nela

REVOKE ALL ON SCHEMA public FROM PUBLIC;
CREATE SCHEMA nela AUTHORIZATION nela_owner;
GRANT USAGE ON SCHEMA nela TO nela_app;

ALTER ROLE nela_owner SET search_path = nela;
ALTER ROLE nela_app   SET search_path = nela;

-- Exclusion constraint for overlapping tenancies (V3, PT-03); extensions need a superuser.
CREATE EXTENSION IF NOT EXISTS btree_gist SCHEMA nela;

-- Proof of separation (expected: both false).
SELECT has_database_privilege('erika_app', 'nela', 'CONNECT')  AS erika_app_can_open_nela,
       has_database_privilege('nela_app',  'erika', 'CONNECT') AS nela_app_can_open_erika;
