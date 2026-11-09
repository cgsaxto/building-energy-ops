#!/usr/bin/env bash
# Creates the two database roles from ADR-0008 and the application schema.
#
#   energyops_owner  owns the schema; used only by Flyway (DDL)
#   energyops_app    used by core-api at runtime: DML only, no DDL, no superuser
#
# Runs once on first container start (docker-entrypoint-initdb.d). The same script is used by
# Testcontainers in core-api's integration tests, so tests and Compose share one setup.
set -euo pipefail

: "${ENERGYOPS_OWNER_PASSWORD:?must be set}"
: "${ENERGYOPS_APP_PASSWORD:?must be set}"

psql -v ON_ERROR_STOP=1 \
     --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
     -v owner_pw="$ENERGYOPS_OWNER_PASSWORD" -v app_pw="$ENERGYOPS_APP_PASSWORD" <<'SQL'
CREATE ROLE energyops_owner LOGIN PASSWORD :'owner_pw';
CREATE ROLE energyops_app   LOGIN PASSWORD :'app_pw';

-- Nobody but the owner may create objects; drop PostgreSQL's legacy public grants.
REVOKE ALL ON SCHEMA public FROM PUBLIC;
REVOKE CREATE ON DATABASE :"DBNAME" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"DBNAME" TO energyops_owner, energyops_app;

CREATE SCHEMA energyops AUTHORIZATION energyops_owner;
GRANT USAGE ON SCHEMA energyops TO energyops_app;

-- Every table/sequence Flyway creates later is usable (but not alterable) by the app role.
ALTER DEFAULT PRIVILEGES FOR ROLE energyops_owner IN SCHEMA energyops
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO energyops_app;
ALTER DEFAULT PRIVILEGES FOR ROLE energyops_owner IN SCHEMA energyops
    GRANT USAGE, SELECT ON SEQUENCES TO energyops_app;

ALTER ROLE energyops_owner SET search_path = energyops;
ALTER ROLE energyops_app   SET search_path = energyops;
SQL
