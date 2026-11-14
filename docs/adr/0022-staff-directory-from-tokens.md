# ADR-0022: Staff directory provisioned from access tokens, with fixed demo user ids

**Status:** Proposed · **Date:** 2026-11-14 · **Amends:** ADR-0007 (where names and emails come from)

## Context
Phase 4 needs to know about people the current request isn't from:

- `building_assignment` links a building to a facility manager's Keycloak subject (ADR-0007), and the
  energy manager must be able to pick a facility manager to assign;
- a case is auto-assigned to the building's facility manager (CASE-02), and assignment, SLA and verification
  emails (NOT-01) go to that person's address;
- the case history shows who did what by name.

ADR-0007 keeps assignments in the platform's own tables and says names are "resolved from Keycloak", without
saying how. There are two problems:

1. **No stable ids in the demo.** The committed realm export gives users no `id`, so Keycloak generates a new
   random subject on every import. Seed data (`building_assignment` for Aoife and CRK-01) and integration
   tests can't refer to a subject that changes each time the container starts.
2. **Looking people up.** core-api only sees the caller's token. Emailing an assignee who isn't the caller
   needs their address from somewhere.

## Decision
- **Fixed user ids in the realm export.** Each demo user gets an explicit `id` (a UUID), so its `sub` claim
  is the same in Compose, in Testcontainers and after every re-import. The demo seed refers to these ids.
- **A new `staff` module** (amending ADR-0003's module list) **with a `staff_member` table**: subject (PK), username, display name, email, realm roles
  and `last_seen_at`. It is the platform's own directory of people it can assign and notify.
- **Just-in-time provisioning.** After a token is validated, a request from a human user (one holding one of
  the platform's realm roles, ADR-0007) upserts their row from the token claims (`sub`, `preferred_username`,
  `name`, `email`, realm roles). Machine clients hold none and are skipped. This happens once per access token
  (its `jti`): a token's claims can't change, so later requests with the same token don't write, and the next
  login refreshes the row straight away.
- **The demo seed** inserts the five demo users with their fixed ids, so the scenario works before anyone has
  logged in. In a real deployment, someone appears once they have logged in once, and that's also the point
  at which they can be assigned.
- Published API `StaffDirectory`: look up a member by subject or username. `buildings` uses it to check that
  an assignee exists and is a `FACILITY_MANAGER`. `cases` and `notification` use it for names and emails.
- **Leavers:** a member stays in the table, since history refers to them. Deactivating a user and handing
  over their assignments is left to the energy manager (Phase 4 doesn't automate it).

## Consequences
- Works offline, in Testcontainers and with any OIDC provider that issues these standard claims. No admin
  credentials for the identity provider are stored in core-api.
- A user who has never logged in (outside the demo seed) can't be assigned yet. For an SME this is an
  acceptable onboarding step ("log in once, then the energy manager assigns you"), and it is documented.
- Names and emails can be one token stale. If an address changes in the IdP, the old one is used until the
  user's next token (a few minutes with Keycloak's default lifetime, or their next login).

## Alternatives considered
- **Keycloak Admin API with a service account** (`view-users`): always current, and users needn't have logged
  in. But core-api would hold admin credentials, depend on Keycloak-specific APIs (ADR-0007 wants the IdP to be
  replaceable) and fail to notify anyone when Keycloak is down. It could be added later as a sync job filling
  the same table.
- **Usernames instead of subjects as keys:** stable in the demo without fixing ids, but usernames can be
  renamed in an IdP while `sub` can't. ADR-0007 already chose the subject.
- **Emails and names as JWT-only data, never stored:** emails to anyone other than the caller would be
  impossible.
