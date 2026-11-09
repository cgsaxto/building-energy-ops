"""HTTP surface of the analytics service.

The real work arrives through SQS (ADR-0005, from Phase 3). HTTP only serves health checks and,
later, metrics and a development-only analyse endpoint.
"""

import os

from fastapi import FastAPI
from pydantic import BaseModel

from analytics import __version__

app = FastAPI(
    title="Building Energy Ops - analytics",
    version=__version__,
    summary="Baselines, anomaly detection and verification maths.",
)


class Health(BaseModel):
    status: str
    service: str
    version: str
    git_sha: str


@app.get("/health")
def health() -> Health:
    """Liveness/readiness probe used by Docker Compose and ECS."""
    return Health(
        status="UP",
        service="analytics",
        version=__version__,
        git_sha=os.environ.get("GIT_SHA", "unknown"),
    )
