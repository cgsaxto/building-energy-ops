# ADR-0016: Local AWS emulation with S3Mock and ElasticMQ

**Status:** Accepted · **Date:** 2026-11-09 · **Supersedes:** the "locally via LocalStack" notes in ADR-0004, ADR-0005 and the architecture docs

## Context
The design assumed LocalStack for S3 and SQS in local development and tests. Phase 1 checked this in
practice:

- `localstack/localstack:2026.10.6` **exits with code 55** ("License activation failed… set the
  `LOCALSTACK_AUTH_TOKEN` variable") when no auth token is provided. Every contributor and every CI run
  would need a LocalStack account and a secret.
- `minio/minio` is no longer listed on Docker Hub, so MinIO is no reliable replacement for S3.

The platform needs only a small slice of AWS: S3 (put, get, list, copy, delete) and SQS (send, receive,
delete, visibility, dead-letter queues). KMS and S3 event notifications aren't used.

## Decision
- **S3:** `adobe/s3mock:5.2.3` (Apache-2.0, actively maintained, made for testing). The bucket `energyops`
  is created on start through `COM_ADOBE_TESTING_S3MOCK_STORE_INITIAL_BUCKETS`.
- **SQS:** `softwaremill/elasticmq-native:1.7.1` (Apache-2.0). Queues and DLQs are declared in
  `infra/compose/sqs/elasticmq.conf`, mirroring what Terraform creates in AWS: `analysis-requests` and
  `analysis-results`, each with a DLQ and `maxReceiveCount = 5`.
- The same images and config files are used by Docker Compose **and** by Testcontainers. Integration
  tests mount the files from `infra/compose/`.
- The application talks to both through the standard AWS SDK v2 / Spring Cloud AWS clients with endpoint
  overrides. **No emulator-specific code.**

## Consequences
- No accounts or tokens. `docker compose up` and CI work out of the box.
- Proven in Phase 1: `AwsIntegrationIT` sends/receives an SQS message, checks both redrive policies, and
  writes/reads an S3 object; `scripts/smoke.sh` checks the same against the Compose stack.
- Emulator fidelity is lower than LocalStack's: no IAM, no KMS, no S3 Object Lock. IAM and KMS behaviour
  must be validated in AWS itself (Phase 7). This is acceptable because the application never relies on
  them in code paths that tests exercise.
- Neither image ships a shell HTTP client, so Compose waits for them as *started*, not *healthy*. core-api
  doesn't need them during startup.

## Alternatives considered
- **LocalStack with an auth token:** works, but puts a secret into every contributor's setup and into CI
  for features we don't need.
- **Older, token-free LocalStack image:** pinning an outdated image to avoid licensing is fragile and
  not a reasonable choice for a portfolio.
- **Real AWS in tests:** cost, credentials in CI, and slower feedback.
