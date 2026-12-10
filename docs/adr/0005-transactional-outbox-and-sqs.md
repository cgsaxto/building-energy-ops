# ADR-0005: Transactional outbox and SQS for analysis jobs

**Status:** Accepted · **Date:** 2026-11-08

## Context
After an import commits, analysis *must* be requested. After a case is resolved, verification *must*
eventually run. Two failure classes can leave a case waiting forever, without anyone noticing:

1. **Dual write on the sending side:** core-api commits but crashes before sending the job.
2. **Lost completion on the receiving side:** the analytics service writes `results.json`, then crashes
   before sending the completion message. A naive retry ("results exist → skip") would never send it, and
   the job would hang.

## Decision

### Sending jobs (core-api)
- **Transactional outbox** via **Spring Modulith's Event Publication Registry** (JDBC). Events are written
  to `event_publication` in the same transaction as the business change and retried until listeners
  succeed.
- `AnalysisRequested` / `VerificationRequested` are **externalised to SQS**: through Spring Modulith's SQS
  support if it works with the pinned versions, otherwise a small relay over Spring Cloud AWS. Decided by
  Phase 1 integration tests.

### Processing jobs (analytics)
For each request message:
1. While working, extend the message visibility timeout (heartbeat).
2. If `jobs/{job_id}/results.json` exists **and** its embedded `job_id` and `extract_sha256` match the
   manifest, **reuse it**. Otherwise compute and write it (a single S3 PUT, so it's atomic).
3. **Always** send `AnalysisCompleted {job_id, result_key, result_sha256}`, even when the result was reused.
4. **Only after the send succeeds**, delete (acknowledge) the request message.

A crash at any step makes the request reappear and the steps repeat. The worst case is a *duplicate*
completion message, never a missing one.

### Applying results (core-api)
- Read and verify the result file (SHA-256), then in **one database transaction**:
  `INSERT INTO applied_job_result(job_id) … ON CONFLICT DO NOTHING`. If the row was inserted, mark the job
  `COMPLETED`, store candidates or verification results, and publish follow-up events (outbox). Commit.
- Then delete the SQS message. If the job was already applied, just delete it.
- **Deduplicate on `job_id`, not on SQS message ID**: a retried job sends a *new* completion message with a
  different message ID.

### Safety nets
- Every queue has a **DLQ** (max 5 receives); DLQ depth > 0 raises an alert.
- **Watchdog:** a job `QUEUED`/`RUNNING` for > 60 min is re-requested with the same `job_id`. After 3
  attempts it's marked `FAILED` and the energy manager is alerted.

### Failure-scenario integration tests (Testcontainers)
| Scenario | Expected |
|---|---|
| Analytics crashes after writing `results.json`, before sending completion | Redelivery reuses the result, sends completion; case opened **exactly once** |
| Two completion messages for one job | Applied once |
| core-api crashes after commit, before deleting the message | Redelivered; no double application |
| Poison request ends up in the DLQ | Watchdog retries, then `FAILED` + alert |

Crashes are simulated with a test-only fault-injection hook (enabled by an environment variable in tests,
absent from production images).

## Consequences
- No silently stuck cases, with crash-recovery and idempotency guarantees verified directly by Testcontainers integration tests.
- Consumers must tolerate duplicates and out-of-order delivery. A result for a job no longer
  `QUEUED`/`RUNNING` is ignored.
- `event_publication` needs housekeeping: purge completed entries after 7 days.

## Alternatives considered
- **Hand-rolled outbox:** the same mechanics with more code. The pattern is still described here.
- **Synchronous HTTP:** simpler, but provides no back-pressure, retry durability, or DLQ isolation.
- **Kafka / RabbitMQ:** overkill or extra operations for a few jobs per day.
