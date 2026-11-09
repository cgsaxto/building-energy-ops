# analytics

Python service that computes baselines, anomaly detections and verifications
([ADR-0004](../../docs/adr/0004-python-analytics-service.md),
[methods](../../docs/analytics.md)). Phase 1 contains only the service skeleton and health endpoint.

```bash
uv sync                      # create .venv with Python 3.12 and dependencies
uv run pytest                # tests
uv run ruff check . && uv run ruff format --check .
uv run analytics             # serve on http://127.0.0.1:8000 (GET /health, /docs)
```
