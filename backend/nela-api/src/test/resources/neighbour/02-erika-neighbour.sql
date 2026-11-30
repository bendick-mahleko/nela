-- Test-only: simulates ERIKA's database on the same PostgreSQL server (Software Design §2),
-- set up the way ERIKA's own bootstrap does it, so NeighbourIsolationIT can prove that neither
-- app's roles can open the other's database.
CREATE DATABASE erika;
CREATE ROLE erika_app LOGIN PASSWORD 'erika_app_dev'
    NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
REVOKE CONNECT ON DATABASE erika FROM PUBLIC;
GRANT  CONNECT ON DATABASE erika TO erika_app;
