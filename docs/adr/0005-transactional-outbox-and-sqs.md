# ADR-0005: Transactional outbox and SQS for analysis jobs

**Status:** Proposed · **Date:** 2026-11-08

## Context
After an import commits, analysis *must* be requested. After a case is resolved, verification *must*
eventually run. If the process crashes between "DB commit" and "send message", a bad weekend could go
undetected or a fix never verified, without anyone noticing (the *dual-write problem*).

## Decision
- **Transactional outbox** via **Spring Modulith's Event Publication Registry** (JDBC). Events are stored
  in `event_publication` in the same transaction as the business change. They're marked complete only after
  the listener succeeds; incomplete ones are retried on a schedule and at startup.
- In-process listeners use `@ApplicationModuleListener` (async, after commit, own transaction).
- Job requests (`AnalysisRequested`, `VerificationRequested`) are **externalised to SQS**, using Spring
  Modulith's SQS externalisation if it's available for the pinned versions, otherwise a small relay over
  Spring Cloud AWS. This is checked in Phase 1.
- **At-least-once** delivery, so consumers are idempotent: analytics keys on `job_id` (it skips if `results.json`
  exists), and core-api records processed message IDs in `processed_message`.
- Queues: `analysis-requests`, `analysis-results`, each with a **DLQ** (max 5 receives). A DLQ depth > 0
  triggers an alert.
- Locally via LocalStack.

## Consequences
- No silently lost jobs.
- Consumers must tolerate duplicates and out-of-order results. A result for a job that's no longer
  `QUEUED/RUNNING` is ignored.
- `event_publication` needs housekeeping (purge completed entries after 7 days).

## Alternatives considered
- **Hand-rolled outbox:** same mechanics, more code. The pattern is still documented here so it can be
  explained without the framework.
- **Kafka:** overkill and costly for a few jobs per day.
- **RabbitMQ:** fine locally, but SQS is managed in AWS.
- **`@Scheduled` polling for "pending analysis":** works, but is slower and couples scheduling with workflow.
