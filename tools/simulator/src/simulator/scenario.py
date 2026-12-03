"""Plays a demo story end to end against a running stack and checks every outcome (docs/demo-scenario.md).

Unlike ``replay``, it stops at the story's checkpoints, acts as the people in it through the public API, and
waits for the platform, including the real analytics worker, before it goes on:

1. replay until the fault has been delivered, then expect the case (reference, type, severity, assignee), and
   acknowledge it as the facility manager;
2. replay until the story's resolution, then record the fix in a comment and resolve the case at that time;
3. replay until the reporting period has been delivered, then expect the verification's recovery and savings,
   checked against the simulator's ground truth, and the case's resulting state;
4. close a verified case as the energy manager, replay the rest and check what else the story says.

It needs a fresh stack (``make clean && make up``): the story's reference numbers assume no earlier cases.
Times the platform takes from its own clock (case opening, SLA dates) are today's, not the story's.
Standard library only.
"""

from __future__ import annotations

import csv
import json
import time
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path

from simulator import replay


class StoryMismatchError(AssertionError):
    pass


@dataclass(frozen=True)
class Story:
    preset: str
    building: str
    facility_manager: str
    severity: str
    detected_by: str  # replay up to this delivery time, then expect the case
    resolved_at: str
    verified_by: str  # replay up to this delivery time, then expect the verification
    recovery: str
    savings: str
    savings_reason: str | None  # why NOT_ESTIMABLE (docs/analytics.md §4.3)
    case_after: str  # the case's state once the verification is applied
    planned_activities: tuple[dict, ...] = ()
    final_checks: tuple[str, ...] = field(default=())
    case_type: str = "NON_WORKING_DAY_HIGH_USAGE"
    fix_comment: str = "Weekend HVAC schedule restored after the BMS firmware update."
    action_taken: str = "Restored the weekend setback; vendor to preserve schedules"
    verification: str = "ANALYSED"  # DEFERRED: the type isn't verified from readings (6e); closed as unverified


CORK = dict(
    building="CRK-01",
    facility_manager="fm.cork",
    severity="HIGH",
    detected_by="2026-10-05T05:00:00Z",  # Sunday 4 Oct's file, Mon 5 Oct 06:00 IST
    resolved_at="2026-10-08T13:10:00Z",  # Thu 8 Oct 14:10 IST
    verified_by="2026-10-23T05:00:00Z",  # Thursday 22 Oct's file completes the reporting period
    # Secondary scenario 2: Galway registers its Saturday workshop in advance.
    planned_activities=(
        dict(
            building="GWY-01",
            user="fm.galway",
            startsAt="2026-10-17T09:00:00+01:00",
            endsAt="2026-10-17T17:00:00+01:00",
            note="Client workshop",
        ),
    ),
)

STORIES = {
    "brightwater-oct-2026": Story(
        preset="brightwater-oct-2026",
        recovery="RECOVERED",
        savings="INDICATIVE",
        savings_reason=None,
        case_after="VERIFIED",
        final_checks=("no-galway-case", "dublin-meter-2-data-quality-case", "only-corks-case-and-dublins-data-quality"),
        **CORK,
    ),
    # Secondary scenario 3: the fix didn't work.
    "brightwater-oct-2026-not-fixed": Story(
        preset="brightwater-oct-2026-not-fixed",
        recovery="NOT_RECOVERED",
        savings="NOT_ESTIMABLE",  # the fault is still there: no saving to report yet
        savings_reason="FAULT_NOT_RECOVERED",
        case_after="INVESTIGATING",
        final_checks=("clock-change-weekend-occurrence", "only-corks-case-and-dublins-data-quality"),
        **CORK,
    ),
    # Phase 6e: the night-time base load creeps up 5 % a week; its verification is deferred.
    "crk-creep-2026": Story(
        preset="crk-creep-2026",
        building="CRK-01",
        facility_manager="fm.cork",
        severity="LOW",  # one week at the first alert's rise: about 46 kWh, EUR 11 a week
        detected_by="2026-08-17T04:00:00Z",  # Sunday 16 Aug's file, Mon 17 Aug 05:00 IST
        resolved_at="2026-09-03T13:30:00Z",
        verified_by="2026-09-07T04:00:00Z",  # a week on, the energy manager has checked on site
        recovery="",
        savings="",
        savings_reason=None,
        case_after="CLOSED",
        case_type="AFTER_HOURS_BASELOAD_CREEP",
        fix_comment="BMS night setback restored: the controls change had raised it a little every week.",
        action_taken="Restored the night setback schedule on the BMS",
        verification="DEFERRED",
        final_checks=("no-other-case",),
    ),
    # Secondary scenario 4: three faulty weekends before the fix, so savings can be ESTIMATED.
    "gwy-sep-2026": Story(
        preset="gwy-sep-2026",
        building="GWY-01",
        facility_manager="fm.galway",
        severity="MEDIUM",
        detected_by="2026-09-07T05:00:00Z",
        resolved_at="2026-09-22T10:00:00Z",
        verified_by="2026-10-07T05:00:00Z",
        recovery="RECOVERED",
        savings="ESTIMATED",
        savings_reason=None,
        case_after="VERIFIED",
        final_checks=("only-galways-case",),
    ),
}


class Api:
    """The public API as the story's people, through the demo users' password grant."""

    def __init__(
        self,
        api: str,
        token_url: str,
        client_id: str = "energyops-console",
        client_secret: str | None = None,
        password: str = "demo",
    ):
        self.api = api.rstrip("/")
        self.token_url = token_url
        self.client_id = client_id
        self.client_secret = client_secret or None
        self.password = password
        self._tokens: dict[str, tuple[str, float]] = {}

    def token(self, user: str) -> str:
        cached = self._tokens.get(user)
        if cached and cached[1] > time.monotonic():
            return cached[0]
        form = {
            "grant_type": "password",
            "client_id": self.client_id,
            "username": user,
            "password": self.password,
        }
        if self.client_secret:
            form["client_secret"] = self.client_secret
        body = urllib.parse.urlencode(form).encode()
        with urllib.request.urlopen(urllib.request.Request(self.token_url, data=body), timeout=30) as r:
            payload = json.load(r)
        self._tokens[user] = (payload["access_token"], time.monotonic() + payload.get("expires_in", 300) - 30)
        return payload["access_token"]

    def call(
        self,
        method: str,
        path: str,
        user: str,
        body: dict | None = None,
        etag: str | None = None,
        timeout: float = 60.0,
    ) -> tuple[int, dict | list | None, str | None]:
        headers = {"Authorization": f"Bearer {self.token(user)}", "Content-Type": "application/json"}
        if etag:
            headers["If-Match"] = etag
        data = json.dumps(body).encode() if body is not None else (b"" if method == "POST" else None)
        request = urllib.request.Request(self.api + path, data=data, method=method, headers=headers)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as r:
                text = r.read().decode()
                return r.status, json.loads(text) if text else None, r.headers.get("ETag")
        except urllib.error.HTTPError as e:
            return e.code, None, None


def play(
    story: Story,
    folder: Path,
    api: Api,
    uploader: replay.Uploader,
    log: Callable[[str], None] = print,
    timeout: float = 600.0,
) -> None:
    """Raises StoryMismatchError at the first outcome that differs from the story."""

    def check(condition: bool, message: str) -> None:
        if not condition:
            raise StoryMismatchError(message)
        log(f"  ok  {message}")

    def await_value(read: Callable[[], object], what: str):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            value = read()
            if value:
                return value
            time.sleep(3)
        raise StoryMismatchError(f"timed out after {timeout:.0f} s waiting for {what}")

    status, cases, _ = api.call("GET", "/api/v1/cases?limit=1", "energy.manager")
    check(status == 200 and not cases["items"], "a fresh stack: no cases yet (otherwise make clean && make up)")
    for activity in story.planned_activities:
        status, _, _ = api.call(
            "POST",
            f"/api/v1/buildings/{activity['building']}/planned-activities",
            activity["user"],
            {k: activity[k] for k in ("startsAt", "endsAt", "note")},
        )
        check(status == 201, f"{activity['user']} registered the planned activity '{activity['note']}'")

    log(f"Replaying until {story.detected_by}")
    replay.replay(folder, uploader, until=story.detected_by, log=lambda _: None)

    def case_of_building():
        status, page, _ = api.call("GET", f"/api/v1/cases?building={story.building}", "energy.manager")
        return page["items"][0] if status == 200 and page["items"] else None

    case = await_value(case_of_building, f"a case for {story.building}")
    ref = case["reference"]
    check(ref == "EN-2026-0001", f"the first case of the year is {ref} (expected EN-2026-0001)")
    check(case["type"] == story.case_type, f"{ref} is {case['type']}")
    check(case["severity"] == story.severity, f"{ref} is {case['severity']} (expected {story.severity})")
    check(
        case["state"] == "ASSIGNED" and case["assignee"]["username"] == story.facility_manager,
        f"{ref} is {case['state']}, assigned to {case['assignee']['username'] if case['assignee'] else None}",
    )

    fm = story.facility_manager
    _, _, etag = api.call("GET", f"/api/v1/cases/{ref}", fm)
    status, _, etag = api.call("POST", f"/api/v1/cases/{ref}/acknowledge", fm, etag=etag)
    check(status == 200, f"{fm} acknowledged {ref}")

    log(f"Replaying until {story.resolved_at}")
    replay.replay(folder, uploader, until=story.resolved_at, after=story.detected_by, log=lambda _: None)
    _, _, etag = api.call("GET", f"/api/v1/cases/{ref}", fm)  # later weekends may have added occurrences
    status, _, _ = api.call(
        "POST",
        f"/api/v1/cases/{ref}/comments",
        fm,
        {"body": story.fix_comment},
    )
    check(status == 201, f"{fm} recorded the fix in a comment")
    status, _, _ = api.call(
        "POST",
        f"/api/v1/cases/{ref}/resolve",
        fm,
        {
            "rootCause": "HVAC_SCHEDULE",
            "actionTaken": story.action_taken,
            "resolvedAt": story.resolved_at,
        },
        etag=etag,
    )
    check(status == 200, f"{fm} resolved {ref} at {story.resolved_at} (HVAC_SCHEDULE)")

    log(f"Replaying until {story.verified_by}")
    replay.replay(folder, uploader, until=story.verified_by, after=story.resolved_at, log=lambda _: None)
    if story.verification == "DEFERRED":
        _deferred(story, ref, api, check, await_value)
        log("Replaying the rest")
        replay.replay(folder, uploader, after=story.verified_by, log=lambda _: None)
        for name in story.final_checks:
            FINAL_CHECKS[name](api, check, await_value)
        return

    def completed_verification():
        status, detail, _ = api.call("GET", f"/api/v1/cases/{ref}", "energy.manager")
        done = [v for v in detail["verifications"] if v["status"] == "COMPLETED"] if status == 200 else []
        return (detail, done[0]) if done else None

    detail, verification = await_value(completed_verification, f"the verification of {ref}")
    check(
        verification["recoveryOutcome"] == story.recovery,
        f"recovery {verification['recoveryOutcome']} (expected {story.recovery})",
    )
    check(
        verification["savingsStatus"] == story.savings,
        f"savings {verification['savingsStatus']} (expected {story.savings}), "
        f"based on {verification['faultDaysUsed']} fault days",
    )
    check(
        verification["savingsReason"] == story.savings_reason,
        f"savings reason {verification['savingsReason']} (expected {story.savings_reason})",
    )
    truth = true_avoided_kwh(folder, story)
    avoided = verification["avoidedKwh"]
    if story.savings == "NOT_ESTIMABLE":
        figures = ("avoidedKwh", "avoidedEur", "annualKwh", "annualEur", "annualKgCo2")
        check(
            all(verification[f] is None for f in figures),
            "no avoided or annualised figures are reported",
        )
    elif story.savings == "ESTIMATED":
        check(
            verification["avoidedCiLowKwh"] <= truth <= verification["avoidedCiHighKwh"],
            f"the 90 % CI {verification['avoidedCiLowKwh']}-{verification['avoidedCiHighKwh']} kWh contains "
            f"the true {truth:.0f} kWh",
        )
    elif story.recovery == "RECOVERED":
        check(
            abs(avoided - truth) <= 0.15 * truth,
            f"the indicative {avoided} kWh is within 15 % of the true {truth:.0f} kWh",
        )
    if verification["annualKwh"] is not None:
        log(
            f"      annualised: {verification['annualKwh']} kWh, EUR {verification['annualEur']}, "
            f"{verification['annualKgCo2']} kg CO2"
        )

    def case_state():
        _, d, _ = api.call("GET", f"/api/v1/cases/{ref}", "energy.manager")
        return d if d["state"] == story.case_after else None

    detail = await_value(case_state, f"{ref} to be {story.case_after}")
    check(detail["state"] == story.case_after, f"{ref} is {detail['state']}")
    if story.case_after == "INVESTIGATING":
        check(detail["reopenCount"] == 1, f"{ref} was reopened once")
    if story.case_after == "VERIFIED":
        _, _, etag = api.call("GET", f"/api/v1/cases/{ref}", "energy.manager")
        status, closed, _ = api.call("POST", f"/api/v1/cases/{ref}/close", "energy.manager", etag=etag)
        check(status == 200 and closed["state"] == "CLOSED", f"the energy manager closed {ref}")

    log("Replaying the rest")
    replay.replay(folder, uploader, after=story.verified_by, log=lambda _: None)
    for name in story.final_checks:
        FINAL_CHECKS[name](api, check, await_value)


def _deferred(story: Story, ref: str, api, check, await_value) -> None:
    """6e: no verification from readings; recorded as DEFERRED, in the history, and closed as unverified by the
    energy manager after checking on site."""

    def deferred():
        _, d, _ = api.call("GET", f"/api/v1/cases/{ref}", "energy.manager")
        found = [v for v in d["verifications"] if v["status"] == "DEFERRED"]
        return (d, found[0]) if found else None

    detail, verification = await_value(deferred, f"the deferred verification of {ref}")
    check(detail["state"] == "MONITORING", f"{ref} waits in MONITORING; verification {verification['status']}")
    kinds = [h["kind"] for h in detail["history"]]
    check("VERIFICATION_DEFERRED" in kinds, f"{ref}'s history: {' -> '.join(kinds)}")
    _, _, etag = api.call("GET", f"/api/v1/cases/{ref}", "energy.manager")
    status, closed, _ = api.call(
        "POST",
        f"/api/v1/cases/{ref}/close-unverified",
        "energy.manager",
        {"note": "Night-time base load back to its summer level, checked on site."},
        etag=etag,
    )
    check(status == 200 and closed["state"] == "CLOSED", f"the energy manager closed {ref} as unverified")


def true_avoided_kwh(folder: Path, story: Story) -> float:
    """Ground truth under the persistence assumption: the fault's mean real effect per faulty day before the fix
    (simulator labels and daily totals) times the reporting period's 4 affected days."""
    labels = json.loads((folder / "labels.json").read_text(encoding="utf-8"))
    resolved_on = story.resolved_at[:10]
    fault_days = [
        d
        for lb in labels
        if lb["type"] == "hvac_weekend_schedule" and lb["building"] == story.building
        for d in lb["affected_days"]
        if d < resolved_on
    ]
    with (folder / "daily_totals.csv").open(encoding="utf-8") as f:
        effect = {
            r["day"]: float(r["kwh"]) - float(r["kwh_without_events"])
            for r in csv.DictReader(f)
            if r["building"] == story.building
        }
    return sum(effect[d] for d in fault_days) / len(fault_days) * 4


def _no_galway_case(api, check, await_value):
    _, page, _ = api.call("GET", "/api/v1/cases?building=GWY-01", "energy.manager")
    check(not page["items"], "Galway's registered workshop raised no case")


def _dublin_data_quality_case(api, check, await_value):
    def case():
        _, page, _ = api.call("GET", "/api/v1/cases?building=DUB-01", "energy.manager")
        return [c for c in page["items"] if c["type"] == "DATA_QUALITY"]

    cases = await_value(case, "Dublin's data-quality case")
    check(
        len(cases) == 1 and cases[0]["mprn"] == "10000000102" and cases[0]["assignee"]["username"] == "energy.manager",
        f"one DATA_QUALITY case for Dublin meter 2 ({cases[0]['reference']}), for the energy manager",
    )


def _clock_change_weekend_occurrence(api, check, await_value):
    """6b-3: the fault still there on 24-26 Oct (bank holiday Monday) is found although 25 Oct, the clock change,
    can't be judged; the occurrence keeps its span apart from the days with evidence."""

    def occurrence():
        _, detail, _ = api.call("GET", "/api/v1/cases/EN-2026-0001", "energy.manager")
        return next((o for o in detail["occurrences"] if o["firstDay"] == "2026-10-24"), None)

    o = await_value(occurrence, "the 24-26 Oct occurrence of EN-2026-0001")
    check(
        o["lastDay"] == "2026-10-26"
        and o["evidenceDays"] == ["2026-10-24", "2026-10-26"]
        and o["unassessedDays"] == ["2026-10-25"],
        f"EN-2026-0001 spans {o['firstDay']}..{o['lastDay']}: evidence {o['evidenceDays']}, "
        f"not judged {o['unassessedDays']} (the clock change)",
    )


def _cases(*expected: str):
    def check_cases(api, check, await_value):
        _, page, _ = api.call("GET", "/api/v1/cases?limit=50", "energy.manager")
        found = sorted((c["reference"], c["type"]) for c in page["items"])
        check(found == sorted(expected_pairs), f"exactly these cases, no other: {found}")

    expected_pairs = [tuple(e.split(" ")) for e in expected]
    return check_cases


FINAL_CHECKS = {
    "no-other-case": _cases("EN-2026-0001 AFTER_HOURS_BASELOAD_CREEP"),
    "only-galways-case": _cases("EN-2026-0001 NON_WORKING_DAY_HIGH_USAGE"),
    "only-corks-case-and-dublins-data-quality": _cases(
        "EN-2026-0001 NON_WORKING_DAY_HIGH_USAGE", "EN-2026-0002 DATA_QUALITY"
    ),
    "no-galway-case": _no_galway_case,
    "dublin-meter-2-data-quality-case": _dublin_data_quality_case,
    "clock-change-weekend-occurrence": _clock_change_weekend_occurrence,
}
