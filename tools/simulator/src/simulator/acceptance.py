"""Phase 7f Step 4 acceptance checks against a live stack (local Compose or AWS eu-west-1).

Standard library only so it runs unmodified inside the minimal ARM64 `demo-runner` container
or directly from an operator workstation.
"""

from __future__ import annotations

import base64
import hashlib
import re
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Callable

from simulator import replay, scenario

EXPECTED_BRIGHTWATER_ANNUAL_KWH = 19303.0
DEFAULT_ANNUAL_TOLERANCE = 0.15

_ACTUATOR_LEAK_RE = re.compile(
    r'"status"\s*:\s*"(UP|DOWN|OUT_OF_SERVICE)"|"components"\s*:|^# (HELP|TYPE) |jvm_memory_used_bytes',
    re.MULTILINE,
)


class AcceptanceError(AssertionError):
    pass


def _assert(condition: bool, message: str, log: Callable[[str], None] = print) -> None:
    if not condition:
        raise AcceptanceError(message)
    log(f"  PASS  {message}")


def _http_raw(
    url: str,
    *,
    method: str = "GET",
    headers: dict[str, str] | None = None,
    data: bytes | None = None,
    timeout: float = 30.0,
) -> tuple[int, dict[str, str], bytes]:
    req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            hdrs = {k.lower(): v for k, v in resp.headers.items()}
            return resp.status, hdrs, resp.read()
    except urllib.error.HTTPError as e:
        hdrs = {k.lower(): v for k, v in (e.headers.items() if e.headers else [])}
        body = e.read() if e.fp is not None else b""
        return e.code, hdrs, body


def check_story_outcome(
    api: scenario.Api,
    *,
    case_ref: str = "EN-2026-0001",
    expected_annual_kwh: float = EXPECTED_BRIGHTWATER_ANNUAL_KWH,
    tolerance: float = DEFAULT_ANNUAL_TOLERANCE,
    log: Callable[[str], None] = print,
) -> dict:
    """Verifies Cork's Brightwater case outcome: RECOVERED + INDICATIVE + annual savings ~19,303 kWh."""
    status, detail, _ = api.call("GET", f"/api/v1/cases/{case_ref}", "energy.manager")
    _assert(status == 200 and isinstance(detail, dict), f"GET /api/v1/cases/{case_ref} returned 200", log)
    _assert(detail.get("state") == "CLOSED", f"{case_ref} is CLOSED (got {detail.get('state')})", log)

    done = [v for v in detail.get("verifications", []) if v.get("status") == "COMPLETED"]
    _assert(len(done) >= 1, f"{case_ref} has a COMPLETED verification", log)
    v = done[0]
    _assert(
        v.get("recoveryOutcome") == "RECOVERED",
        f"{case_ref} recoveryOutcome is RECOVERED (got {v.get('recoveryOutcome')})",
        log,
    )
    _assert(
        v.get("savingsStatus") == "INDICATIVE",
        f"{case_ref} savingsStatus is INDICATIVE (got {v.get('savingsStatus')})",
        log,
    )
    annual_kwh = v.get("annualKwh")
    _assert(annual_kwh is not None, f"{case_ref} reports annualKwh ({annual_kwh})", log)
    low = expected_annual_kwh * (1.0 - tolerance)
    high = expected_annual_kwh * (1.0 + tolerance)
    _assert(
        low <= float(annual_kwh) <= high,
        f"{case_ref} annualKwh={annual_kwh} is within {tolerance:.0%} of {expected_annual_kwh:.0f} kWh "
        f"[{low:.0f}, {high:.0f}]",
        log,
    )
    return detail


def check_rbac(api: scenario.Api, *, log: Callable[[str], None] = print) -> None:
    """Verifies fm.cork sees only Cork (CRK-01) and viewer gets daily-only consumption (403 on hourly)."""
    status, buildings, _ = api.call("GET", "/api/v1/buildings", "fm.cork")
    _assert(status == 200 and isinstance(buildings, list), "fm.cork GET /api/v1/buildings returned 200", log)
    codes = sorted(b["code"] for b in buildings)
    _assert(codes == ["CRK-01"], f"fm.cork sees only Cork building (codes={codes})", log)

    status, cases_page, _ = api.call("GET", "/api/v1/cases?limit=50", "fm.cork")
    _assert(status == 200 and isinstance(cases_page, dict), "fm.cork GET /api/v1/cases returned 200", log)
    case_buildings = sorted({c["building"] for c in cases_page.get("items", [])})
    _assert(
        case_buildings in (["CRK-01"], []),
        f"fm.cork cases are strictly scoped to CRK-01 (saw {case_buildings})",
        log,
    )

    dub_bldg_status, _, _ = api.call("GET", "/api/v1/buildings/DUB-01", "fm.cork")
    _assert(
        dub_bldg_status in (403, 404),
        f"fm.cork cannot read DUB-01 building (HTTP {dub_bldg_status})",
        log,
    )
    dub_cons_status, _, _ = api.call("GET", "/api/v1/buildings/DUB-01/consumption?granularity=day", "fm.cork")
    _assert(
        dub_cons_status in (403, 404),
        f"fm.cork cannot read DUB-01 consumption (HTTP {dub_cons_status})",
        log,
    )

    hour_status, _, _ = api.call("GET", "/api/v1/buildings/CRK-01/consumption?granularity=hour", "viewer")
    _assert(hour_status == 403, f"viewer denied hourly consumption with HTTP 403 (got {hour_status})", log)

    day_status, day_body, _ = api.call("GET", "/api/v1/buildings/CRK-01/consumption?granularity=day", "viewer")
    _assert(
        day_status == 200 and isinstance(day_body, dict) and day_body.get("granularity") == "day",
        f"viewer allowed daily consumption (HTTP {day_status}, points={len((day_body or {}).get('points', []))})",
        log,
    )


def check_report_integrity(
    api: scenario.Api,
    *,
    case_ref: str = "EN-2026-0001",
    log: Callable[[str], None] = print,
) -> str:
    """Downloads Cork's PDF verification report and checks SHA-256 against metadata, ETag, and Repr-Digest."""
    status, reports, _ = api.call("GET", f"/api/v1/cases/{case_ref}/reports", "energy.manager")
    _assert(
        status == 200 and isinstance(reports, list) and len(reports) >= 1,
        f"GET /api/v1/cases/{case_ref}/reports returned {len(reports) if isinstance(reports, list) else 0} report(s)",
        log,
    )
    report = reports[0]
    expected_hex = report["sha256"]
    href = report["href"]
    token = api.token("energy.manager")

    dl_status, hdrs, pdf_bytes = _http_raw(
        f"{api.api}{href}",
        headers={"Authorization": f"Bearer {token}"},
        timeout=60.0,
    )
    _assert(dl_status == 200, f"GET {href} returned HTTP 200 ({len(pdf_bytes)} bytes)", log)
    _assert(pdf_bytes.startswith(b"%PDF"), "downloaded report starts with %PDF magic bytes", log)

    actual_digest = hashlib.sha256(pdf_bytes).digest()
    actual_hex = actual_digest.hex()
    expected_repr = f"sha-256=:{base64.b64encode(actual_digest).decode()}:"

    _assert(
        actual_hex == expected_hex,
        f"downloaded PDF SHA-256 matches report metadata ({actual_hex[:16]}...)",
        log,
    )
    _assert(
        hdrs.get("etag") == f'"{expected_hex}"',
        f"ETag header matches SHA-256 ({hdrs.get('etag')})",
        log,
    )
    _assert(
        hdrs.get("repr-digest") == expected_repr,
        f"Repr-Digest header matches SHA-256 ({hdrs.get('repr-digest')})",
        log,
    )
    return actual_hex


def check_revocation_state(
    api: scenario.Api,
    *,
    username: str,
    user_password: str,
    expect_active: bool,
    role: str = "FACILITY_MANAGER",
    log: Callable[[str], None] = print,
) -> None:
    """Verifies a disposable test user's API access and staff directory listing before/after role revocation."""
    # Always request a brand-new token (never reuse cached tokens across revocation transitions).
    fresh_user_api = scenario.Api(
        api.api,
        api.token_url,
        client_id=api.client_id,
        client_secret=api.client_secret,
        password=user_password,
    )
    api_status, _, _ = fresh_user_api.call("GET", "/api/v1/buildings", username)
    expected_status = 200 if expect_active else 403
    _assert(
        api_status == expected_status,
        f"fresh token for '{username}' GET /api/v1/buildings returned HTTP {api_status} (expected {expected_status})",
        log,
    )

    staff_status, staff_list, _ = api.call("GET", f"/api/v1/staff?role={urllib.parse.quote(role)}", "energy.manager")
    _assert(
        staff_status == 200 and isinstance(staff_list, list),
        f"GET /api/v1/staff?role={role} returned 200",
        log,
    )
    usernames = {m["username"] for m in staff_list}
    if expect_active:
        _assert(username in usernames, f"staff directory lists '{username}' under {role} before revocation", log)
    else:
        _assert(
            username not in usernames,
            f"staff directory cleared '{username}' from {role} after revocation (ADR-0022)",
            log,
        )


def check_external_security(
    *,
    console_url: str,
    auth_url: str,
    realm: str = replay.DEFAULT_REALM,
    demo_client_id: str = "demo-runner",
    demo_client_secret: str | None = None,
    real_password: str | None = None,
    expected_csp_origin: str | None = None,
    log: Callable[[str], None] = print,
) -> None:
    """Verifies public perimeter hardening: admin/actuator blocked, dev creds rejected, hardened CSP headers."""
    console_base = console_url.rstrip("/")
    auth_base = auth_url.rstrip("/")
    csp_origin = (expected_csp_origin or auth_base).rstrip("/")
    token_url = replay.token_url_for(auth_base, realm)

    # 1. Keycloak admin & master realm must return 404 externally
    for blocked in ("/admin/", "/admin/master/console/", "/realms/master/.well-known/openid-configuration"):
        st, _, _ = _http_raw(f"{auth_base}{blocked}")
        _assert(st == 404, f"external {auth_base}{blocked} blocked with 404 (got {st})", log)

    # 2. Public /actuator/* must never leak Actuator JSON or Prometheus metrics
    for act in ("/actuator/health", "/actuator/health/readiness", "/actuator/prometheus", "/actuator/info"):
        st, _, body = _http_raw(f"{console_base}{act}")
        text = body.decode("utf-8", errors="replace")
        _assert(
            not _ACTUATOR_LEAK_RE.search(text),
            f"external {console_base}{act} (HTTP {st}) leaks no Actuator JSON or Prometheus metrics",
            log,
        )

    # 3. Dev password `demo` rejected, console public client password grant disabled, old dev secret rejected
    console_pw_form = urllib.parse.urlencode(
        {
            "grant_type": "password",
            "client_id": "energyops-console",
            "username": "energy.manager",
            "password": real_password or "demo",
        }
    ).encode()
    st, _, _ = _http_raw(token_url, method="POST", data=console_pw_form)
    _assert(st in (400, 401), f"energyops-console rejects password grant (HTTP {st})", log)

    if demo_client_secret:
        demo_pw_form = urllib.parse.urlencode(
            {
                "grant_type": "password",
                "client_id": demo_client_id,
                "client_secret": demo_client_secret,
                "username": "energy.manager",
                "password": "demo",
            }
        ).encode()
        st, _, _ = _http_raw(token_url, method="POST", data=demo_pw_form)
        _assert(st in (400, 401), f"default dev password 'demo' rejected by {demo_client_id} (HTTP {st})", log)

    old_secret_form = urllib.parse.urlencode(
        {
            "grant_type": "client_credentials",
            "client_id": "meter-ingestion",
            "client_secret": "meter-ingestion-dev-secret",
            "scope": "readings:write",
        }
    ).encode()
    st, _, _ = _http_raw(token_url, method="POST", data=old_secret_form)
    _assert(st in (400, 401), f"old dev client secret 'meter-ingestion-dev-secret' rejected (HTTP {st})", log)

    # 4. Console HTML response carries strict CSP matching auth_base (no localhost) + security headers
    st, hdrs, _ = _http_raw(f"{console_base}/")
    _assert(st == 200, f"GET {console_base}/ returned HTTP 200", log)
    csp = hdrs.get("content-security-policy", "")
    _assert(bool(csp), "Content-Security-Policy header is present on console root", log)
    _assert(
        "localhost" not in csp and "127.0.0.1" not in csp,
        "Content-Security-Policy contains no localhost/127.0.0.1 origins",
        log,
    )
    _assert(csp_origin in csp, f"Content-Security-Policy scopes auth origin to {csp_origin}", log)
    _assert("frame-ancestors 'none'" in csp, "Content-Security-Policy enforces frame-ancestors 'none'", log)
    _assert(
        hdrs.get("x-content-type-options", "").lower() == "nosniff",
        "X-Content-Type-Options: nosniff is present",
        log,
    )
    _assert(
        hdrs.get("referrer-policy", "").lower() == "same-origin",
        "Referrer-Policy: same-origin is present",
        log,
    )


def check_demo_runner_disabled(
    *,
    auth_url: str,
    realm: str = replay.DEFAULT_REALM,
    demo_client_id: str = "demo-runner",
    demo_client_secret: str | None = None,
    real_password: str,
    log: Callable[[str], None] = print,
) -> None:
    """Verifies the demo-runner client is disabled in Keycloak even with valid credentials (Step 3)."""
    token_url = replay.token_url_for(auth_url.rstrip("/"), realm)
    form = {
        "grant_type": "password",
        "client_id": demo_client_id,
        "username": "energy.manager",
        "password": real_password,
    }
    if demo_client_secret:
        form["client_secret"] = demo_client_secret
    st, _, _ = _http_raw(token_url, method="POST", data=urllib.parse.urlencode(form).encode())
    _assert(
        st in (400, 401),
        f"{demo_client_id} client is disabled and rejects even valid credentials (HTTP {st})",
        log,
    )
