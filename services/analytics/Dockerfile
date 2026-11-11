# syntax=docker/dockerfile:1
# Build context: repository root (the image needs contracts/ for runtime validation, ADR-0021).
FROM python:3.12-slim-bookworm AS build
COPY --from=ghcr.io/astral-sh/uv:0.11.16 /uv /usr/local/bin/uv
ENV UV_COMPILE_BYTECODE=1 UV_LINK_MODE=copy UV_PYTHON_DOWNLOADS=never
WORKDIR /app
# Dependencies first (cached layer), then the project itself. Dev dependencies (incl. the simulator) are excluded.
COPY services/analytics/pyproject.toml services/analytics/uv.lock services/analytics/README.md ./
RUN uv sync --frozen --no-dev --no-install-project
COPY services/analytics/src ./src
RUN uv sync --frozen --no-dev

FROM python:3.12-slim-bookworm
ARG GIT_SHA=unknown
ENV PATH="/app/.venv/bin:$PATH" PYTHONUNBUFFERED=1 GIT_SHA=${GIT_SHA} \
    ANALYTICS_HOST=0.0.0.0 ANALYTICS_PORT=8000 ANALYTICS_CONTRACTS_DIR=/app/contracts/analysis
RUN useradd --system --uid 10001 --no-create-home analytics
COPY --from=build --chown=analytics:analytics /app /app
COPY --chown=analytics:analytics contracts /app/contracts
WORKDIR /app
USER analytics
EXPOSE 8000
HEALTHCHECK --interval=10s --timeout=3s --start-period=10s --retries=5 \
    CMD ["python", "-c", "import urllib.request,sys; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:8000/health', timeout=2).status == 200 else 1)"]
CMD ["analytics"]
