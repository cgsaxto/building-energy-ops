"""Building Energy Ops analytics service.

Computes baselines, detections and verifications from extracts prepared by core-api. It has no
database access and no knowledge of cases or users (ADR-0004).
"""

from importlib.metadata import version

__version__ = version("analytics")


def main() -> None:
    """Run the HTTP server (health, metrics, development endpoints)."""
    import os

    import uvicorn

    from analytics import logs

    logs.configure("analytics")
    uvicorn.run(
        "analytics.app:app",
        host=os.environ.get("ANALYTICS_HOST", "127.0.0.1"),
        port=int(os.environ.get("ANALYTICS_PORT", "8000")),
        log_config=logs.uvicorn_config("analytics"),
    )
