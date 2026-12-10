# ADR-0017: Publish job events to SQS through a Spring Cloud AWS relay

**Status:** Accepted · **Date:** 2026-11-09 · **Resolves:** the open point in ADR-0005 ("Modulith SQS externalisation if available, otherwise a relay")

## Context
ADR-0005 left one choice to Phase 1: externalise `AnalysisRequested` / `VerificationRequested` to SQS
with Spring Modulith's own SQS support, or write a small relay. The check showed:

- `org.springframework.modulith:spring-modulith-events-aws-sqs` was last released as **1.3.12**. There's
  no 2.x artefact, and the project uses Spring Modulith **2.1.2** with Spring Boot **4.1.2**.
- Spring Cloud AWS **4.2.1** (`spring-cloud-aws-starter-sqs`) works with this Boot version. This is
  proven by `AwsIntegrationIT`, which uses `SqsTemplate` and `SqsAsyncClient` against ElasticMQ.

## Decision
- Implement a small **outbox relay** in the `analysis` module (Phase 3):
  `@ApplicationModuleListener` on `AnalysisRequested` / `VerificationRequested` → `SqsTemplate.send(...)`.
- Because the listener runs through Spring Modulith's Event Publication Registry, the event is marked
  complete **only after** the SQS send returns. A crash or SQS outage leaves it incomplete, so it's retried
  (republish on restart is enabled, plus a scheduled resubmission). This is exactly the outbox guarantee
  ADR-0005 asks for.
- The message carries `job_id` as an attribute and in the body. Duplicates caused by a retry after a
  successful send are absorbed by the consumer-side idempotency already defined in ADR-0005.
- Queue names are configuration, not code.

### Required tests (Phase 3)
| Scenario | Expected |
|---|---|
| SQS unavailable when the event is published (send throws) | Publication stays incomplete; after SQS recovers, resubmission delivers the message **once**; the business transaction that published it is not rolled back |
| Send succeeds, process crashes **before** the publication is marked complete | On restart the event is republished → the queue holds a **duplicate**; downstream effect (job processed, result applied) happens **exactly once** thanks to `job_id` idempotency (ADR-0005) |
| Relay listener throws after a successful send (simulated crash) | Same as above: duplicate message, single effect |

Crashes are simulated with the same test-only fault-injection hook as ADR-0005.

## Consequences
- About 30 lines of code that we own and test, instead of a framework module that doesn't exist for this
  version line.
- The relay keeps the transactional outbox boundary explicit, minimal, and directly verifiable in integration tests.
- If Spring Modulith adds SQS externalisation for 2.x later, the relay can be replaced without changing
  publishers.

## Alternatives considered
- **Downgrade to Spring Modulith 1.3 / Spring Boot 3:** rejected; it would give up the version set
  ADR-0002 just confirmed.
- **Use AMQP externalisation with RabbitMQ instead of SQS:** rejected; it changes the AWS deployment plan
  (ADR-0011).
