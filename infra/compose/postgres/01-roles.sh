#!/usr/bin/env bash
# Creates the two application roles from ADR-0008, the application schema, and the dedicated
# Keycloak database and role:
#
#   energyops_owner  owns the energyops schema; used only by Flyway (DDL)
#   energyops_app    used by core-api at runtime: DML only, no DDL, no superuser
#   keycloak         owns the keycloak database; isolated from the energyops database
#
# Runs once on first container start (docker-entrypoint-initdb.d) in Compose and Testcontainers,
# and can also be run remotely against RDS PostgreSQL 17 by a non-superuser master user
# (using PGHOST/PGPORT/PGUSER/PGPASSWORD/PGDATABASE/PGSSLMODE). Idempotent across re-runs.
set -euo pipefail

: "${ENERGYOPS_OWNER_PASSWORD:?must be set}"
: "${ENERGYOPS_APP_PASSWORD:?must be set}"
: "${KEYCLOAK_DB_PASSWORD:?must be set}"

DB_ADMIN_USER="${PGUSER:-${POSTGRES_USER:?PGUSER or POSTGRES_USER must be set}}"
DB_NAME="${PGDATABASE:-${POSTGRES_DB:-energyops}}"
KEYCLOAK_DB="${KEYCLOAK_DB_NAME:-keycloak}"
KEYCLOAK_USER="${KEYCLOAK_DB_USER:-keycloak}"

psql -v ON_ERROR_STOP=1 \
     --username "$DB_ADMIN_USER" --dbname "$DB_NAME" \
     -v owner_pw="$ENERGYOPS_OWNER_PASSWORD" \
     -v app_pw="$ENERGYOPS_APP_PASSWORD" \
     -v kc_db="$KEYCLOAK_DB" \
     -v kc_user="$KEYCLOAK_USER" \
     -v kc_pw="$KEYCLOAK_DB_PASSWORD" <<'SQL'
SELECT format('CREATE ROLE energyops_owner LOGIN PASSWORD %L', :'owner_pw')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'energyops_owner') \gexec
SELECT format('ALTER ROLE energyops_owner LOGIN PASSWORD %L', :'owner_pw') \gexec

SELECT format('CREATE ROLE energyops_app LOGIN PASSWORD %L', :'app_pw')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'energyops_app') \gexec
SELECT format('ALTER ROLE energyops_app LOGIN PASSWORD %L', :'app_pw') \gexec

SELECT format('CREATE ROLE %I LOGIN PASSWORD %L', :'kc_user', :'kc_pw')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'kc_user') \gexec
SELECT format('ALTER ROLE %I LOGIN PASSWORD %L', :'kc_user', :'kc_pw') \gexec

-- Nobody but the owner may create objects; isolate the energyops database from other roles (e.g. keycloak).
REVOKE ALL ON SCHEMA public FROM PUBLIC;
REVOKE ALL ON DATABASE :"DBNAME" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"DBNAME" TO energyops_owner, energyops_app;

-- On RDS PostgreSQL 17 the master account is not a superuser: CREATEROLE grants ADMIN without
-- INHERIT or SET, so temporarily grant both to create objects owned by the role, then revoke them.
GRANT energyops_owner TO CURRENT_USER WITH INHERIT TRUE, SET TRUE;

CREATE SCHEMA IF NOT EXISTS energyops AUTHORIZATION energyops_owner;
GRANT USAGE ON SCHEMA energyops TO energyops_app;

-- Every table/sequence Flyway creates later is usable (but not alterable) by the app role.
ALTER DEFAULT PRIVILEGES FOR ROLE energyops_owner IN SCHEMA energyops
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO energyops_app;
ALTER DEFAULT PRIVILEGES FOR ROLE energyops_owner IN SCHEMA energyops
    GRANT USAGE, SELECT ON SEQUENCES TO energyops_app;

ALTER ROLE energyops_owner SET search_path = energyops;
ALTER ROLE energyops_app   SET search_path = energyops;

REVOKE INHERIT OPTION FOR energyops_owner FROM CURRENT_USER;
REVOKE SET OPTION FOR energyops_owner FROM CURRENT_USER;

-- Dedicated database and role for Keycloak, isolated from energyops.
SELECT format('GRANT %I TO CURRENT_USER WITH INHERIT TRUE, SET TRUE', :'kc_user') \gexec

SELECT format('CREATE DATABASE %I OWNER %I', :'kc_db', :'kc_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = :'kc_db') \gexec

SELECT format('REVOKE ALL ON DATABASE %I FROM PUBLIC', :'kc_db') \gexec
SELECT format('GRANT ALL ON DATABASE %I TO %I', :'kc_db', :'kc_user') \gexec

SELECT format('REVOKE INHERIT OPTION FOR %I FROM CURRENT_USER', :'kc_user') \gexec
SELECT format('REVOKE SET OPTION FOR %I FROM CURRENT_USER', :'kc_user') \gexec
SQL
