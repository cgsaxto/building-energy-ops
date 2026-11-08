# ADR-0002: Java 25 and Spring Boot 4 for the core API

**Status:** Proposed · **Date:** 2026-11-08

## Context
- Target market: software engineering roles in Ireland, where Java/Spring dominates enterprise, fintech
  and energy/utility back-office systems.
- The author's other project is Python/FastAPI. A second Python backend adds depth but not breadth.
- The core of this system is workflow and correctness (state machine, SLAs, idempotent imports,
  scheduling), which suits a strongly typed, mature stack. Number-crunching lives elsewhere (ADR-0004).

## Decision
- **Java 25 (LTS)**, **Spring Boot 4.x**, **Maven** via the wrapper. Exact versions pinned in Phase 1
  after compatibility checks (Spring Modulith, springdoc, Testcontainers).
- Use `record` for value objects and events (`Kwh`, `Mprn`, `ReportingPeriod`), `sealed` interfaces for
  event families, and pattern-matching `switch` in the state machine.
- **Virtual threads** on. Blocking JDBC keeps code simple; no reactive stack.
- `BigDecimal` for energy and money in the domain. Doubles only inside the analytics service.

## Consequences
- The portfolio shows both Python and Java.
- Learning curve on Spring. Mitigation: a Spring-free domain layer (ADR-0003).

## Alternatives considered
- **Python/FastAPI only:** fastest, but no breadth.
- **Kotlin + Spring:** nice, but fewer Irish job ads ask for it.
- **C#/.NET:** strong in Ireland too, but less shared tooling with the Python side.
- **Spring WebFlux:** unnecessary with virtual threads.
