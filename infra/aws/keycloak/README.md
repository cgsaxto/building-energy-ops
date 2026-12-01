# AWS Keycloak realm

`realm-energyops.json` is the hardened realm import for AWS deployments (as opposed to the local development realm under `infra/compose/keycloak/`):

- **No secrets or passwords in git.** Client secrets are substituted from environment variables at import time, and the five demo staff accounts are imported without `credentials` so passwords must be set after deployment (via the Keycloak Admin Console or `kcadm.sh`).
- **AWS origin only.** `energyops-console` allows only `${CONSOLE_ORIGIN}` in `redirectUris` and `webOrigins` (no `localhost`), requires PKCE (`S256`), and disables password grants (`directAccessGrantsEnabled: false`).
- **Demo runner disabled by default.** `demo-runner` is a confidential client (`directAccessGrantsEnabled: true`, `energyops-api` audience) imported with `enabled: false`; enable it only while running a live demo (`make demo` / `make demo-check`) and disable it afterwards.
- **Brute-force protection enabled.** Locks out temporarily after 5 failed attempts (`waitIncrementSeconds: 60`, up to `maxFailureWaitSeconds: 900`).
- **Fixed demo user ids, `STAFF`, and SES simulator emails.** Keeps the five fixed UUIDs used by `R__brightwater_demo.sql` and the `STAFF` role required by ADR-0022. User emails use Amazon SES mailbox simulator addresses (`success+<username>@simulator.amazonses.com`, paired with `db/demo-aws/R__zz_brightwater_demo_aws_emails.sql`) because SES sandbox rejects `.example` domains.
- **Custom ECS Fargate image (`infra/aws/keycloak/Dockerfile`).** Pre-builds Keycloak for PostgreSQL + health endpoints (`kc.sh build`), packages `realm-energyops.json` and the official AWS RDS `eu-west-1` CA bundle (`/etc/ssl/certs/aws-rds-eu-west-1-bundle.pem`), and starts with `start --optimized --import-realm` (never `start-dev`). The public ALB allows only `/realms/energyops/*` and `/resources/*` and returns `404` for `/admin` and `/realms/master`.

## Importing with placeholder replacement

Start Keycloak with `--import-realm` and `-Dkeycloak.migration.replace-placeholders=true` (via `JAVA_OPTS_APPEND`), supplying:

| Variable | Purpose |
|---|---|
| `CONSOLE_ORIGIN` | Public HTTPS origin of the staff console, without trailing slash (e.g. `https://energyops.example.com`) |
| `METER_INGESTION_CLIENT_SECRET` | Client secret for the `meter-ingestion` machine client (from AWS Secrets Manager) |
| `DEMO_RUNNER_CLIENT_SECRET` | Client secret for the `demo-runner` client (disabled until a demo runs; from AWS Secrets Manager) |

Keycloak only imports the realm when it does not already exist in the database.
