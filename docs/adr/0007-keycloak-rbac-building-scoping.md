# ADR-0007: Keycloak, roles and building-scoped access

**Status:** Proposed · **Date:** 2026-11-08

## Context
Three kinds of humans (energy manager, facility managers, viewers) and one machine client (the meter-file
uploader) need different access. Facility managers must only see their own buildings: consumption patterns
reveal when a building is empty (threat T5). The setup must run offline in Docker Compose and be replaceable
by an enterprise IdP.

## Decision
- **Keycloak** realm export with demo users (`energy.manager`, `fm.dublin`, `fm.cork`, `fm.galway`,
  `viewer`) committed under `infra/compose/keycloak/`.
- core-api is an **OAuth2 resource server** validating JWTs.
- Realm roles: `ENERGY_MANAGER`, `FACILITY_MANAGER`, `VIEWER`, `ADMIN`.
- **Machine client** `meter-ingestion` uses the client-credentials grant with scope `readings:write`. It can
  only call the upload endpoint.
- **Building scoping** is enforced in the application layer:
  - assignments live in `building_assignment` (the platform's own data, not a Keycloak attribute), so
    the energy manager can change them in the app;
  - every query for building-owned data goes through a `BuildingScope` resolved from the caller.
    Repositories take it as a required parameter, so it can't be forgotten;
  - `@PreAuthorize` covers role checks on application services.
- A parameterised test covers the **role × endpoint × building** matrix (allow/deny for every cell).

## Consequences
- Realistic, IdP-agnostic setup; least privilege for the machine client.
- Scoping relies on discipline enforced by API shape (a required parameter) and tests, not by the database
  (see ADR-0008).

## Alternatives considered
- **Building list as a JWT claim:** stale until token refresh, and managed outside the app.
- **PostgreSQL row-level security:** see ADR-0008.
- **Cognito / Auth0:** no faithful offline emulation, or external SaaS.
