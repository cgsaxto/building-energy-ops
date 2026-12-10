# ADR-0003: Modular monolith with Spring Modulith

**Status:** Accepted · **Date:** 2026-11-08

## Context
The domain splits naturally into `buildings`, `ingestion`, `analysis`, `cases`, `verification`,
`notification` and `audit`. Data volume is tiny (≈ 100 k readings/year), so no module needs independent
scaling. Microservices would add network calls and distributed consistency problems for no benefit, but
an unenforced monolith tends to decay.

## Decision
- One deployable `core-api`, one top-level package per module (`io.github.cgsaxto.energyops.cases`, …).
- **Spring Modulith**:
  - `ApplicationModules.of(...).verify()` in CI enforces boundaries;
  - modules interact through **domain events** (e.g. `cases` never calls `verification` directly; it
    publishes `CaseResolved`);
  - generated module diagrams go into `docs/`.
- Each module: `api / application / domain / infrastructure`; `domain` is plain Java.
- The case state machine is a hand-written domain class (enum + transition table + guards), not Spring
  State Machine.

## Consequences
- Clear seams; `analysis` + `verification` could be extracted later if needed.
- Architectural discipline without premature distribution: keeps deployment simple while Spring Modulith tests enforce module boundaries continuously.
- One shared database; a test checks that each module's repositories only touch its own tables.

## Alternatives considered
- **Microservices per module:** rejected; the operational cost outweighs any benefit at this scale.
- **Unverified packages:** rejected; boundaries erode.
- **Spring State Machine:** rejected; heavyweight for 7 states and hard to unit-test.
