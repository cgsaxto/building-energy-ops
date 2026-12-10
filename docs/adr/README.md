# Architecture Decision Records

Format: lightweight [Nygard-style ADRs](https://cognitect.com/blog/2011/11/15/documenting-architecture-decisions):
Context → Decision → Consequences → Alternatives considered. Accepted ADRs are never edited; they are
superseded by new ones.

| # | Title | Status |
|---|---|---|
| [0001](0001-record-architecture-decisions.md) | Record architecture decisions | Accepted |
| [0002](0002-java-spring-boot-core-api.md) | Java 25 and Spring Boot 4 for the core API | Accepted |
| [0003](0003-modular-monolith-spring-modulith.md) | Modular monolith with Spring Modulith | Accepted |
| [0004](0004-python-analytics-service.md) | Separate Python service for analytics | Accepted |
| [0005](0005-transactional-outbox-and-sqs.md) | Transactional outbox and SQS for analysis jobs | Accepted |
| [0006](0006-revisioned-interval-data-in-postgresql.md) | Revisioned interval data in plain PostgreSQL | Accepted |
| [0007](0007-keycloak-rbac-building-scoping.md) | Keycloak, roles and building-scoped access | Accepted |
| [0008](0008-postgresql-flyway-jpa.md) | PostgreSQL, Flyway and JPA | Accepted |
| [0009](0009-idempotent-daily-batch-ingestion.md) | Idempotent daily batch ingestion of HDF files | Accepted |
| [0010](0010-irish-working-day-calendar.md) | Irish working-day calendar for detection and SLAs | Accepted |
| [0011](0011-aws-eu-west-1-terraform.md) | AWS eu-west-1, ECS Fargate and Terraform | Accepted (amended in Phase 7e & [0026](0026-aws-network-without-nat.md)) |
| [0012](0012-statistical-baseline-before-ml.md) | Statistical baseline (TOWT) first; ML must beat it | Accepted |
| [0013](0013-monorepo.md) | Single monorepo | Accepted |
| [0014](0014-verification-recovery-and-savings.md) | Verification reports recovery and savings separately | Accepted |
| [0015](0015-synthetic-data-simulator.md) | Synthetic data simulator with fault injection | Accepted |
| [0016](0016-local-aws-emulation.md) | Local AWS emulation with S3Mock and ElasticMQ | Accepted |
| [0017](0017-sqs-relay-with-spring-cloud-aws.md) | Publish job events to SQS through a Spring Cloud AWS relay | Accepted |
| [0018](0018-weather-sources.md) | Weather from Open-Meteo daily, replaced by Met Éireann monthly | Accepted |
| [0019](0019-hdf-parsing-rules.md) | HDF parsing rules from Phase 1 findings | Accepted |
| [0020](0020-reading-revision-semantics.md) | Reading revision semantics: what may be skipped, ties, resends, batch processing | Accepted |
| [0021](0021-analysis-extract-format.md) | Analysis extracts as gzipped CSV with a JSON manifest, checked against shared contracts | Accepted |
| [0022](0022-staff-directory-from-tokens.md) | Staff directory provisioned from access tokens, with fixed demo user ids | Accepted |
| [0023](0023-console-stack.md) | Staff console as a React single-page app, signed in with PKCE, on the API's origin | Accepted |
| [0024](0024-verification-reports.md) | Verification reports as PDFs rendered in core-api with PDFBox, kept in S3 | Accepted |
| [0025](0025-observability.md) | Open formats for metrics, logs and traces; Prometheus, Grafana and Tempo locally | Accepted (AWS telemetry added in Phase 7e) |
| [0026](0026-aws-network-without-nat.md) | AWS network topology without NAT: public-subnet Fargate with zero public ingress, private RDS, S3 Gateway Endpoint and Cloud Map DNS | Accepted |
| [0027](0027-eu-smart-grid-and-region-portability.md) | EU smart-grid ingestion portability (Spain Datadis CUPS) and dual-region AWS support (`eu-west-1` / `eu-south-2`) | Accepted |

ADRs 0001–0015 were reviewed and accepted on 2026-11-08. ADRs 0016–0019 come from Phase 1 findings and were reviewed and accepted on 2026-11-09. ADR-0020 was accepted on 2026-11-10 after the resend/republication rule was clarified. ADR-0021 was accepted on 2026-11-11 once its three acceptance conditions were met. ADRs 0022–0025 were accepted on 2026-11-29: 0023 and 0025 as written, 0022 once its revocation limits were spelled out, and 0024 once writers at the same time could no longer overwrite each other's report. ADR-0026 was accepted on 2026-12-01 to amend ADR-0011's networking and VPC-endpoint sketch based on `eu-west-1` pricing and weather-import egress requirements. On 2026-12-03 (Phase 7e), ADR-0011 was amended with the four-service ECS topology (no `analytics` HTTP service), two-stack deploy-and-destroy lifecycle, and OIDC CI plan model, and ADR-0025 was extended with the AWS ADOT/CloudWatch/X-Ray telemetry architecture. ADR-0027 was accepted on 2026-12-10 (Milestone 3) to record the pluggable EU smart-meter parser port (Spain Datadis CUPS alongside Ireland's ESB Networks HDF reference dataset) and dual-region AWS Terraform support (`eu-west-1` + `eu-south-2`).
