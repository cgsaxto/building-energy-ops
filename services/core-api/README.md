# core-api

Java 25 / Spring Boot modular monolith: configuration, ingestion, job orchestration, cases, verification.
See [architecture](../../docs/architecture.md) and the [ADRs](../../docs/adr/README.md).

## Run

```bash
./mvnw verify                 # unit tests (surefire) + integration tests *IT (failsafe, needs Docker)
make run-core                 # from repo root: infra in Compose, core-api on the host with profile "local"
```

`application.yml` has **no defaults** for credentials or endpoints, so missing configuration fails at
startup. Local defaults are in `application-local.yml`.

## Confirmed version set (Phase 1, 9 Nov 2026)

ADR-0002 requires the version combination to be proven by an actual build. This set passes
`./mvnw verify` (17 tests: module boundaries, Flyway with least-privilege roles, JWT validation against
Keycloak, SQS and S3 round trips):

| Component | Version | Notes |
|---|---|---|
| JDK | Temurin 25.0.5 | |
| Spring Boot | 4.1.2 | Initializr writes `4.1.2.RELEASE`; the Maven Central artefact is `4.1.2` |
| Spring Modulith | 2.1.2 | Event Publication Registry, JDBC, v2 schema |
| Spring Cloud AWS | 4.2.1 | AWS SDK 2.57.0 |
| springdoc-openapi | 3.2.0 | |
| Hibernate ORM | 7.4.13 | via Boot |
| Flyway | 12.4.0 | via Boot |
| PostgreSQL JDBC | 42.7.14 | via Boot |
| Testcontainers | 2.0.5 | via Boot |
| testcontainers-keycloak | 4.4.0 | |

| Container | Image |
|---|---|
| PostgreSQL | `postgres:17` |
| Keycloak | `quay.io/keycloak/keycloak:26.8.2` |
| SQS | `softwaremill/elasticmq-native:1.7.1` ([ADR-0016](../../docs/adr/0016-local-aws-emulation.md)) |
| S3 | `adobe/s3mock:5.2.3` ([ADR-0016](../../docs/adr/0016-local-aws-emulation.md)) |

Fallbacks found during the check:
- `spring-modulith-events-aws-sqs` has no 2.x release, so job events go out through a relay
  ([ADR-0017](../../docs/adr/0017-sqs-relay-with-spring-cloud-aws.md)).
- LocalStack requires an auth token, so S3Mock and ElasticMQ are used instead (ADR-0016).

## Keycloak realm note

`infra/compose/keycloak/realm-energyops.json` lists Keycloak's built-in client scopes (`basic`, `profile`,
`roles`, …) explicitly. A realm import that defines *any* client scope (here `readings:write`) doesn't
create the built-ins. Without them, tokens have no `sub`, username or `realm_access`. This was found in
Phase 1, and `SecurityIT` guards against it.
