# syntax=docker/dockerfile:1
# Build context: repository root (needs contracts/iot/ for runtime schema validation).
FROM python:3.12-slim-bookworm AS build
COPY --from=ghcr.io/astral-sh/uv:0.11.16 /uv /usr/local/bin/uv
ENV UV_COMPILE_BYTECODE=1 UV_LINK_MODE=copy UV_PYTHON_DOWNLOADS=never
WORKDIR /app
COPY services/iot-bridge/pyproject.toml services/iot-bridge/uv.lock services/iot-bridge/README.md ./
RUN uv sync --frozen --no-dev --no-install-project
COPY services/iot-bridge/src ./src
RUN uv sync --frozen --no-dev

FROM python:3.12-slim-bookworm
ENV PATH="/app/.venv/bin:$PATH" PYTHONUNBUFFERED=1 \
    IOT_BRIDGE_CONTRACTS_DIR=/app/contracts/iot \
    IOT_BRIDGE_METRICS_HOST=0.0.0.0 \
    IOT_BRIDGE_METRICS_PORT=9101
RUN useradd --system --uid 10001 --no-create-home iotbridge \
    && mkdir -p /var/lib/iot-bridge \
    && chown iotbridge:iotbridge /var/lib/iot-bridge
COPY --from=build --chown=iotbridge:iotbridge /app /app
COPY --chown=iotbridge:iotbridge contracts/iot /app/contracts/iot
WORKDIR /app
USER iotbridge
EXPOSE 9101
HEALTHCHECK --interval=10s --timeout=3s --start-period=10s --retries=5 \
    CMD ["python", "-c", "import urllib.request,sys; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:9101/health', timeout=2).status == 200 else 1)"]
CMD ["iot-bridge"]
