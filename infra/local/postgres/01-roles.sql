-- Local/test database bootstrap (runs once as the postgres superuser on first start).
-- DEV-ONLY passwords. On the shared staging/production server the same statements run from
-- infra/staging/postgres/create-nela.sql with generated secrets.
--
-- nela_owner : owns the schema, runs Flyway migrations
-- nela_app   : used by the running application; DML only, no BYPASSRLS
--
-- NELA has its own database (Software Design §2): ERIKA's roles get no CONNECT on it, and
-- NELA's roles get none on ERIKA's database.

CREATE ROLE nela_owner LOGIN PASSWORD 'nela_owner_dev';
CREATE ROLE nela_app   LOGIN PASSWORD 'nela_app_dev'
    NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;

REVOKE CONNECT ON DATABASE nela FROM PUBLIC;
GRANT  CONNECT ON DATABASE nela TO nela_owner, nela_app;

REVOKE ALL ON SCHEMA public FROM PUBLIC;
CREATE SCHEMA nela AUTHORIZATION nela_owner;
GRANT USAGE ON SCHEMA nela TO nela_app;

ALTER ROLE nela_owner SET search_path = nela;
ALTER ROLE nela_app   SET search_path = nela;

-- Exclusion constraint for overlapping tenancies (V3, PT-03). Extensions need a superuser;
-- the migration only uses it.
CREATE EXTENSION IF NOT EXISTS btree_gist SCHEMA nela;
