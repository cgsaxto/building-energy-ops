# ADR-0022: Staff directory provisioned from access tokens, with fixed demo user ids

**Status:** Accepted (2026-11-29, after its revocation limits were spelled out) · **Date:** 2026-11-14 · **Amends:** ADR-0007 (where names and emails come from)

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
- **A new `staff` module** (amending ADR-0003's module list) **with a `staff_member` table**: subject (PK),
  username, display name, email, realm roles, `last_seen_at` and `token_issued_at`. It is the platform's own
  directory of people it can assign and notify.
- **Just-in-time provisioning.** After a token is validated, a request from a human user (one holding one of
  the platform's realm roles, ADR-0007) upserts their row from the token claims (`sub`, `preferred_username`,
  `name`, `email`, realm roles). Machine clients hold none and are skipped.
- **Newer tokens win, enforced in the database.** The row keeps the `iat` of the token it was last refreshed
  from. The upsert itself only updates when the incoming token was issued no earlier
  (`ON CONFLICT … DO UPDATE … WHERE token_issued_at IS NULL OR token_issued_at <= EXCLUDED.token_issued_at`),
  so a slow request carrying an older token can't bring back an old email address or a revoked role, even when
  it races a newer one. Seeded rows (`token_issued_at` NULL) accept any token. Two concurrent first refreshes
  of a new member can collide on the username index, which `ON CONFLICT (subject)` doesn't arbitrate; the loser
  retries once and then takes the update path.
- **Skipping a token already applied is only an optimisation.** core-api remembers, per member, the `jti` it
  last refreshed from and doesn't write again for the same token, since a token's claims can't change. The
  `iat` comparison above is the guarantee; the cache is per instance and may forget.
- **Revoked roles.** When an accepted newer token no longer carries a role the row had, but still carries another
  platform role, the `staff` module publishes `StaffRolesRevoked`. A token with no platform role left is skipped
  like a machine's, so losing the last one isn't seen ([Revocation limits](#revocation-limits)). For `FACILITY_MANAGER`, `buildings` then removes that member's building
  assignments, unless the directory shows the role was granted back in the meantime. Assigning someone the
  directory doesn't list as a facility manager is refused, and so is auto-assigning a case to them (Phase 4b).
- **The demo seed** inserts the five demo users with their fixed ids, so the scenario works before anyone has
  logged in. In a real deployment, someone appears once they have logged in once, and that's also the point
  at which they can be assigned.
- Published API `StaffDirectory`: look up a member by subject or username. `buildings` uses it to check that
  an assignee exists and is a `FACILITY_MANAGER`. `cases` and `notification` use it for names and emails.
- **Leavers:** a member stays in the table, since history refers to them. core-api doesn't notice that someone has
  left ([Revocation limits](#revocation-limits)); handing over their work is left to the energy manager.

## Consequences
- Works offline, in Testcontainers and with any OIDC provider that issues these standard claims. No admin
  credentials for the identity provider are stored in core-api.
- A user who has never logged in (outside the demo seed) can't be assigned yet. For an SME this is an
  acceptable onboarding step ("log in once, then the energy manager assigns you"), and it is documented.
- Names and emails can be one token stale. If an address changes in the IdP, the old one is used until the
  user's next token (a few minutes with Keycloak's default lifetime, or their next login).
- **Revoking someone's access and removing them from the directory are separate.** The first happens by itself
  within minutes. The second often doesn't happen without someone doing it: see the limits below.

## Revocation limits
**Access** comes from the roles in the caller's own token, never from the directory.

- **A token already issued works until it expires.** core-api checks its signature and times and doesn't ask the
  identity provider about it. After a role is removed, an account is disabled or someone signs out, a token
  issued just before still works for up to about 6 minutes: its 5 minute lifetime (`accessTokenLifespan` in the
  realm) plus the 60 s of clock skew Spring Security allows. Keycloak issues the next token with the current
  roles, or refuses it.
- **Removing a facility manager from a building takes effect at their next request,** since their buildings are
  read from the database each time. It doesn't limit someone who is also an energy manager, a viewer or an
  admin: those roles see every building.

**The directory** decides who can be assigned and who is emailed. It only learns from tokens it accepts:

| What happened in the identity provider | What core-api notices |
|---|---|
| Lost a platform role, still has another (facility manager → viewer) | At their next API request with the new token. If it was `FACILITY_MANAGER`, their building assignments are then removed, asynchronously. |
| **Lost their last platform role** | **Nothing, even if they sign in again:** a token without a platform role is skipped. |
| Disabled, deleted, or never signs in again | Nothing. |
| Re-created as a new user with the same username | The username moves to the new subject. The old row, renamed `~<subject>`, keeps its roles, email address and building assignments. |

Until someone steps in, a person the directory still lists:

- **as a facility manager** keeps their building assignments, can be assigned to more buildings, and gets new cases
  automatically if they are a building's only facility manager. With a replacement added beside them there are two
  candidates, so **new cases are assigned to nobody** (CASE-02 needs exactly one). And if the role is ever granted
  back, **they can see all their old buildings again at once**.
- **as an energy manager** keeps getting energy managers' emails: missed deadlines, verification results with their
  savings, failed imports and failed jobs. Data-quality cases follow the same exactly-one rule.

Two more limits apply even when a revocation is noticed:

- **Open cases stay with their assignee.** Neither a revoked role nor removing someone from a building reassigns
  them, so that person keeps getting their deadline and verification emails. Emails already queued go to the
  address stored with them.
- **Tokens issued in the same second can't be put in order:** `iat` is in whole seconds, and an equal one is
  accepted. Used last, the one from before the change brings the old roles back to the directory until a newer
  token arrives. It doesn't bring back removed assignments, and access isn't affected.

**When someone leaves or changes role**, don't rely on core-api to notice:

1. In the identity provider, remove their roles or disable the account, and end their sessions.
2. As an energy manager, remove them from each building
   (`DELETE /api/v1/buildings/{code}/assignments/{username}`), before or when adding their replacement.
3. Reassign each of their open cases.
4. There is no API to remove a role or an email address from the directory. If step 1 took their last platform
   role or disabled the account, whoever runs the database has to clear both in `staff_member` (keep the row:
   history refers to it). **Wait until their last token has expired,** about 6 minutes after step 1: until then, a
   request with it can write them back. For an energy manager, this is what stops the emails to all energy
   managers.

**Not built,** in order of effort: treating a token without platform roles as a revocation when its subject is
already in the directory, which covers people who sign in again; a way for the energy manager to deactivate a
member, which covers leavers too and could also flag their open cases; and the Keycloak Admin API sync below,
which needs nobody to act.

## Alternatives considered
- **Keycloak Admin API with a service account** (`view-users`): always current, and users needn't have logged
  in. But core-api would hold admin credentials, depend on Keycloak-specific APIs (ADR-0007 wants the IdP to be
  replaceable) and fail to notify anyone when Keycloak is down. It could be added later as a sync job filling
  the same table.
- **Usernames instead of subjects as keys:** stable in the demo without fixing ids, but usernames can be
  renamed in an IdP while `sub` can't. ADR-0007 already chose the subject.
- **Emails and names as JWT-only data, never stored:** emails to anyone other than the caller would be
  impossible.
