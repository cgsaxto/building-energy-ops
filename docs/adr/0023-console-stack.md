# ADR-0023: Staff console as a React single-page app, signed in with PKCE, on the API's origin

**Status:** Accepted (2026-11-29) · **Date:** 2026-11-27 · **Builds on:** ADR-0007 (Keycloak, roles, building scoping),
ADR-0014 (savings labels)

## Context
Phase 7 adds the console (UI-01 to UI-03): a portfolio overview, a building chart and a case's before and after.
Its users are a handful of staff signed in through Keycloak; it has no public pages and no search engine
traffic. core-api already answers everything the console shows, scoped to the caller's buildings, so the console
holds no business rules of its own. Three things had to be settled: what the console is built with, how it
signs in, and how its requests reach core-api.

## Decision
- **A single-page app in React 19, TypeScript and Vite** (`web/`). Server state goes through TanStack Query,
  routes through React Router. Styling is plain CSS on a small set of tokens (light and dark), with no component
  library.
- **Charts are drawn as SVG by the console's own components, with `d3-scale` and `d3-shape`** for scales and
  paths (decided in 7b-2 with the building view). Every mark is styled by CSS classes on the theme tokens, so
  light and dark mode, 2px lines, hairline grids and the band's wash follow one stylesheet. Expected consumption is
  drawn in neutral ink rather than a second series colour: it is the reference the actual is read against. The
  pair still passes the palette validator's colour-vision and contrast checks (actual against expected:
  ΔE 16.8 light, 15.9 dark); only its "reads as grey" checks fail, which is the intent. Each chart has a legend,
  a crosshair readout that follows the pointer and the arrow keys, and a table view with every value.
- **Sign-in with authorization code and PKCE** on the existing public client `energyops-console`, through
  `oidc-client-ts`. The access token goes on every API call as a bearer token. It is kept in session storage, so
  closing the tab signs out of the console, and it is refreshed silently. A 401 from core-api starts a new
  sign-in that comes back to the same page. Sign-out ends the Keycloak session and returns to the console;
  the client allows post-logout redirects to its own redirect addresses only (`post.logout.redirect.uris: +`).
- **One origin for the console and the API.** The browser only ever calls `/api` on the console's own origin. In
  development Vite's dev server proxies it (`:5173`); in Compose an nginx container serves the build and proxies
  it (`:3000`, `web/nginx.conf.template`). core-api therefore has no CORS configuration. The browser still talks
  to Keycloak directly for sign-in and token refresh.
- **A strict Content-Security-Policy** from nginx: scripts, styles, fonts and API calls from the console's own
  origin only, with Keycloak named as the one other place the page may connect to, frame or post a form to.
  React's inline `style` attributes need `style-src 'unsafe-inline'`; scripts get no such allowance.

## Alternatives considered
- **A backend-for-frontend holding the tokens** in a server session behind an `HttpOnly` cookie. Script on the
  page could then never read a token, which is the stronger answer to cross-site scripting. It costs another
  service to run and secure, and CSRF protection on every state-changing call. For a demo with seeded users the
  CSP above is the mitigation; a production deployment with real staff accounts should revisit this.
- **Next.js or another server-rendered framework.** Server rendering helps public pages load and be indexed; the
  console has neither need, and a Node server in production would only forward calls to core-api.
- **Pages rendered by core-api** (Thymeleaf). No separate build, but the interactive charts of 7b would be
  hand-written JavaScript anyway, and the API would stop being the only interface the UI uses.
- **Recharts for the charts.** The usual React choice, but it sets colours as SVG attributes, where the theme's
  CSS custom properties don't apply, and a band between two series, shaded day runs and a keyboard-driven
  readout all mean working around its components. Two small d3 modules and our own SVG are less code for these
  charts and keep every mark under the stylesheet.
- **CORS on core-api instead of a proxy.** Works, but every deployment then has to keep core-api's allowed
  origins in step with the console's address, and the browser makes a preflight request before each call.

## Checked
On 2026-11-27, in a browser against the Compose stack after the Cork story: sign-in and the return to the console,
period changes kept across reloads, client-side routes on reload, and sign-out back to Keycloak without a
confirmation page, as `energy.manager` and as `fm.cork` (who sees CRK-01 only,
[screenshot](../img/console/overview-fm.png)). The browser console showed no errors and no CSP violations.

On 2026-11-28, after a fresh Cork story, the building and case pages (7b): the cases list and its filters, the Cork
case's verification and before/after chart ([screenshot](../img/console/case.png)), the hover and keyboard
readouts and table views, the building chart by hour and by day ([screenshot](../img/console/building.png)), as
`energy.manager`, `fm.cork` (only Cork's building and case) and `viewer` (days only, told why). No browser console
messages for any of them.

## Consequences
- The Keycloak address is baked into the build (`VITE_OIDC_AUTHORITY`) and named in the CSP
  (`KEYCLOAK_ORIGIN`); a deployment sets both.
- The AWS deployment must keep the one-origin rule: one host name serving the console's files and routing `/api`
  to core-api.
- Every console address (`:5173`, `:3000`, later the deployed one) has to be in the client's redirect addresses
  and web origins in the realm. A change to the realm export needs a re-import (`make clean`).
- Tokens readable from script are the accepted risk of this design (see the first alternative).
