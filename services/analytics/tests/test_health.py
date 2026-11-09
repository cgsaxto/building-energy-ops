from fastapi.testclient import TestClient

from analytics import __version__
from analytics.app import app

client = TestClient(app)


def test_health_reports_up_with_version() -> None:
    response = client.get("/health")

    assert response.status_code == 200
    body = response.json()
    assert body["status"] == "UP"
    assert body["service"] == "analytics"
    assert body["version"] == __version__


def test_health_exposes_git_sha_from_environment(monkeypatch) -> None:
    monkeypatch.setenv("GIT_SHA", "abc1234")

    assert client.get("/health").json()["git_sha"] == "abc1234"


def test_openapi_document_is_available() -> None:
    response = client.get("/openapi.json")

    assert response.status_code == 200
    assert "/health" in response.json()["paths"]
