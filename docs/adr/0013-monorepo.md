# ADR-0013: Single monorepo

**Status:** Accepted · **Date:** 2026-11-08

## Context
Two services, a simulator, contracts, evaluation code, a web app, infrastructure and docs. A reviewer
should be able to clone one repository and run everything with one command.

## Decision
- One repository: `services/`, `tools/`, `contracts/`, `evaluation/`, `web/`, `infra/`, `docs/`.
- Root `docker-compose.yml` and `Makefile` (`make up`, `make demo`, `make test`).
- GitHub Actions with **path filters** (Java changes don't rebuild Python and vice versa). A `contracts`
  job runs whenever either side or `contracts/` changes.
- Conventional Commits (`feat(cases): …`, `fix(ingestion): …`).

## Consequences
- Easy to review and run; cross-service changes land in one PR.
- Slightly more CI configuration.

## Alternatives considered
- **Repo per service:** common at large companies, but fragments the portfolio.
