# ADR-0020: Reading revision semantics: what may be skipped, ties, and batch processing

**Status:** Accepted (2026-11-10, after clarifying resends) · **Date:** 2026-11-09 · **Refines:** ADR-0006, ADR-0009

## Context
ADR-0006 says an incoming reading that is identical to a stored one is counted as `unchanged` and not
stored, and that the effective reading must not depend on arrival order. Implementing this in Phase 2b
showed that these two statements conflict.

The property test `effectiveReadingsDoNotDependOnArrivalOrder` (random batches, random order) found this
counterexample for one interval, all reads `ACTUAL`:

| Batch | `source_as_of` | kWh |
|---|---|---|
| A | Mon | 1 |
| B | Wed | 1 |
| C | Tue | 2 |

The correct effective value is **1**, because B is the newest source. In the arrival order A, B, C:
B equals A, so it's skipped as "unchanged", and the database never learns that a Wednesday source
confirmed 1. C (Tue) then outranks A (Mon) and wrongly becomes effective. In the order B, A, C the answer
is 1. So skipping identical rows makes the result order-dependent.

## Decision

### What may be skipped
A reading is compared with the interval's **current effective** reading:

| Same value and quality? | Outranks the effective reading? | Outcome | Stored? | Revision event? |
|---|---|---|---|---|
| no stored rows | — | `NEW` | yes | — (new data) |
| yes | no | `UNCHANGED` | **no**: it can never become effective | no |
| yes | yes | `CONFIRMED` | **yes** | no: the effective *value* didn't change |
| no | yes | `REVISED` | yes | yes (`ReadingsRevised`) |
| no | no | `SUPERSEDED_ON_ARRIVAL` | yes (lineage) | no |

Only a row that can **never** become effective may be skipped. With this rule, the effective reading is the
precedence maximum over every batch that ever asserted a value, whatever the arrival order. The property
test covers this, and the counterexample is a fixed regression test.

Comparing with *any* stored revision, rather than with the effective one, is also wrong: a newer file
that re-asserts an older value would be dropped (test
`newerSourceReassertingAnOlderSupersededValueIsStoredAndBecomesEffective`).

### Ties
Order independence holds when no two batches give **different values** for an interval with the **same
quality and the same `source_as_of`**. Such a pair is a genuine conflict with nothing to decide it, and
`batch_seq` (arrival order) is the documented last resort. For uploads without a `sourceAsOf`, the receive
time is used, so ties practically only happen when a provider stamps two different files identically.

### `source_as_of` sources
| Entry point | `source_as_of` | Explicit source version? |
|---|---|---|
| Upload API with `sourceAsOf` | The given instant | **yes** |
| Upload API without `sourceAsOf` | Receive time | no (derived) |
| S3 drop scan | The object's `LastModified` (when the provider delivered it) | no (derived) |

Only an explicit value states *which version of the data* the file is. Derived values say when the
platform received the file, which is enough for ordering but not for telling a resend from a new version.
Each batch stores `source_as_of_explicit`.

### Resends and republications (refines ADR-0009 idempotency)
| Same bytes as a successful import, and … | Classification | Result |
|---|---|---|
| no explicit `sourceAsOf` (plain upload, re-dropped file) | **Resend** of the same source version | Duplicate: `200` with the existing batch; nothing stored |
| explicit `sourceAsOf` ≤ the latest successful import of these bytes | Resend of the same or an older version | Duplicate: `200` with the existing batch |
| explicit `sourceAsOf` > the latest successful import of these bytes | **Republication** as a newer source version | New batch (`202`), processed by the revision rules above: rows become `CONFIRMED` or `REVISED` |

- "The existing batch" is the **latest successful import of these bytes** (newest `source_as_of`, then
  newest arrival). Before any republication that's the original batch; after one, it's the republication,
  because that's the version currently in force.
- The rule is one pure function (`ResendPolicy`), applied at enqueue time **and** again by the worker, which
  marks a queued batch `DUPLICATE` (pointing at that batch) if a matching import completed meanwhile. That
  also covers a drop-scan crash between archiving and deleting a file.
- Uniqueness moved from `file_sha256` to `(file_sha256, source_as_of)` among successful batches (V007).
- *Tested end to end* with HDF files (`ResendAndRepublicationIT`): A (Mon) → resends of A (plain, Mon,
  Sun) all return A's batch → B (Tue) revises → A republished as Wed is a new batch that revises back →
  final values are A's → a plain resend now returns the Wednesday batch → a re-dropped A creates nothing.
  Mutation checks: an SHA-only rule fails the republication step; treating derived timestamps as explicit
  fails the resend step.

### Batch processing (refines ADR-0009)
- **Lease, not a status.** A worker claims the oldest `RECEIVED` batch that nobody holds by setting
  `claimed_until = now() + 10 min` and incrementing `attempts`, in a short transaction of its own. It then
  applies the readings in **one transaction** that also sets `COMPLETED*`, so a crash leaves no partial batch.
  - Failed attempt (exception): the lease is released at once, so the next run retries.
  - Process dies: the lease expires after 10 minutes and another run takes over. This is ADR-0009's
    "recovery after 10 minutes", with no separate recovery job.
  - *Found by a test:* a first version claimed with `FOR UPDATE SKIP LOCKED` alone. That row lock ends when
    the claim transaction commits, so a second worker claimed the **same** batch and another batch was never
    processed. `concurrentWorkersOnTheSameMeterSerialiseThroughAdvisoryLocks` failed until the lease was added.
- After 3 failed attempts the batch is `FAILED` (`failure_reason` set), so a poison file can't block the queue.
- Two workers may process **different** batches for the same meter at the same time. The per-meter
  advisory locks (ADR-0006) serialise them, and the revision rules above make the result independent of who
  wins. Normally ShedLock runs a single worker anyway.
- `UNKNOWN_MPRN` (a meter not registered in the platform) counts toward the 5 % threshold. A file for an
  unregistered meter therefore fails, and can be retried after the meter is added.
- `ImportBatch` is persisted with `JdbcClient` rather than JPA (ADR-0008 lists it as a JPA example): its
  report columns are JSONB, and the worker's row locking is clearer in SQL.

## Consequences
- Lineage stays complete; skipped rows are provably irrelevant.
- `CONFIRMED` rows grow the table slightly when identical data arrives as a newer version (a republication,
  or a different file with the same values). At ≈ 100 k readings/year this doesn't matter.
- Plain resends cost nothing beyond a hash lookup; a provider that wants a resend to count as a new version
  has to say so with `sourceAsOf`.
- The import report gains a `confirmed` count.

## Alternatives considered
- **Never skip anything:** also correct, but stores every resent identical row from older files for no benefit.
- **Make `batch_seq` follow `source_as_of`:** impossible; files arrive in any order.
- **Deduplicate on SHA-256 alone:** a deliberate republication as a newer version would be swallowed, and
  the newer source would never take effect.
- **Treat any newer `source_as_of` as a new version:** every plain resend (receive time) or re-dropped file
  (new `LastModified`) would become a new batch, so a resend could never be recognised as one.
