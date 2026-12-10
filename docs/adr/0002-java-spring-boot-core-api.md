# ADR-0002: Java 25 and Spring Boot 4 for the core API

**Status:** Accepted · **Date:** 2026-11-08

## Context
The core API is mostly about **state, transactions and correctness**, not computation:
- a case lifecycle with guarded transitions, where a missed state means a case is stuck or wrongly closed;
- imports that must be all-or-nothing, idempotent and ordered (ADR-0006, ADR-0009);
- outbox events committed atomically with business changes (ADR-0005);
- SLA arithmetic, where an off-by-one is a silent wrong answer.

Errors in this kind of code are usually *silent*. The stack should catch as many as possible before
runtime, and make transactional boundaries explicit.

A secondary consideration: the analytics service is written in Python, so choosing Java/Spring for the
transactional core keeps the polyglot boundary explicit and leverages mature static typing and transaction tooling.

## Decision
- **Java 25 (LTS)**, **Spring Boot 4.x**, **Maven** via the wrapper.
- Lean on the type system:
  - `sealed` interfaces for case states and events; `switch` over them is **exhaustive**, so adding a state
    without handling it fails compilation;
  - `record` value objects (`Kwh`, `Mprn`, `ReportingPeriod`) that validate in the constructor;
  - `BigDecimal` for energy and money in the domain.
- Use Spring's declarative transactions and JPA optimistic locking for consistency boundaries.
- Virtual threads on; blocking JDBC, no reactive stack.
- **No version combination is assumed to work.** Phase 1 pins exact versions (Spring Boot, Spring
  Modulith, springdoc, Testcontainers, Keycloak, the SQS integration) and confirms them by an actual
  `./mvnw verify` with Testcontainers integration tests (PostgreSQL, JWT validation against Keycloak,
  SQS send/receive). The confirmed set is recorded in `services/core-api/README.md`. If a combination fails,
  the fallback is documented there.

## Consequences
- Many workflow bugs become compile errors or failing unit tests.
- Learning curve on Spring. The domain layer stays framework-free (ADR-0003).

## Alternatives considered
- **Python/FastAPI (as in the author's other project):** fastest to build, but type checking is optional
  and gradual, and the portfolio would show one ecosystem only.
- **Kotlin + Spring:** equally strong type safety (null safety is even better). Java chosen as the more
  conventional option for a first JVM project.
- **C#/.NET:** comparable type system and transaction support; a reasonable alternative.
- **Spring WebFlux:** unnecessary with virtual threads.
