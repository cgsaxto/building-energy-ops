"""Scores alerts against the benchmark's truth (docs/analytics.md §5: misses, false alarms, event-level P/R/F1,
detection delay).

**Events** are faults as ``NON_WORKING_DAY_HIGH_USAGE`` can see them: the non-working days on which the fault
changed consumption. HVAC weekend schedules and lights left on are its targets. Baseload creep is the target of
``AFTER_HOURS_BASELOAD_CREEP``: an alert on creep days is a true anomaly, so not a false alarm, but missing creep
isn't counted against this detector.

* An alert is **true** if its days overlap a target event's days, **other** if they overlap only creep, and a
  **false alarm** otherwise. Alerts belong to the split of their first day.
* An event is **detected** if any alert overlaps it; its **delay** is from its first affected non-working day to
  the morning the first such alert is raised. Events belong to the split of their first affected day.
* Alerts on consecutive weekends that are the same kind (and, if true, about the same event) are one **case**,
  as the platform adds them to the open case as occurrences (CASE-01). Precision is reported per alert and per
  case; a run of false alarms is one false case.
* An event's **relative size** is its mean extra kWh per affected day over the normal building's kWh that day.
"""

from __future__ import annotations

import datetime as dt
import statistics
from dataclasses import dataclass

from simulator.calendar import is_working_day

from evaluation.data import Benchmark, split_of, years
from evaluation.detect import Alert

TARGETS = ("hvac_weekend_schedule", "lighting_left_on")
CASE_GAP_DAYS = 9  # from one weekend's last day to the next weekend's first: still the open case
SIZE_BUCKETS = ((0.0, 0.25), (0.25, 0.5), (0.5, 1.0), (1.0, float("inf")))


@dataclass
class Event:
    fault: str
    building: str
    type: str
    days: set[dt.date]
    rel_size: float

    @property
    def first_day(self) -> dt.date:
        return min(self.days)


def events(bench: Benchmark) -> list[Event]:
    shutdown = frozenset(dt.date.fromisoformat(d) for d in bench.spec["shutdown"])
    kinds = {f["id"]: f["type"] for f in bench.faults()}
    t = bench.truth
    non_working = t["day"].map(lambda d: not is_working_day(d, shutdown)).astype(bool)
    rows = t[(t["fault"] != "") & non_working]
    out = []
    for fault, g in rows.groupby("fault"):
        size = float(((g["kwh"] - g["kwh_without_events"]) / g["kwh_without_events"]).mean())
        out.append(Event(fault, g["building"].iloc[0], kinds[fault], set(g["day"]), size))
    return out


def bucket(size: float) -> str:
    lo, hi = next(b for b in SIZE_BUCKETS if b[0] <= size < b[1])
    return f"{lo:.0%}+" if hi == float("inf") else f"{lo:.0%}-{hi:.0%}"


def score(bench: Benchmark, alerts: list[Alert], split: str) -> dict:
    """NON_WORKING_DAY_HIGH_USAGE only; creep alerts are scored by ``score_creep``."""
    alerts = [a for a in alerts if a.type == "NON_WORKING_DAY_HIGH_USAGE"]
    all_events = events(bench)
    by_building: dict[str, list[Event]] = {}
    for e in all_events:
        by_building.setdefault(e.building, []).append(e)

    def matches(a: Alert) -> list[Event]:
        return [e for e in by_building.get(a.building, []) if e.days & a.days()]

    mine = sorted((a for a in alerts if split_of(a.first_day) == split), key=lambda a: (a.building, a.first_day))
    kinds, about = [], []
    for a in mine:
        m = matches(a)
        target = next((e.fault for e in m if e.type in TARGETS), None)
        kinds.append("true" if target else "other" if m else "false")
        about.append(target or (m[0].fault if m else None))
    cases = {"true": 0, "other": 0, "false": 0}
    for i, (a, kind) in enumerate(zip(mine, kinds, strict=True)):
        previous = mine[i - 1] if i else None
        continues = (
            previous is not None
            and previous.building == a.building
            and kinds[i - 1] == kind
            and about[i - 1] == about[i]
            and (a.first_day - previous.last_day).days <= CASE_GAP_DAYS
        )
        cases[kind] += not continues
    targets = [e for e in all_events if e.type in TARGETS and split_of(e.first_day) == split]
    first_alert: dict[str, dt.date] = {}
    for a in alerts:
        for e in matches(a):
            first_alert[e.fault] = min(first_alert.get(e.fault, a.raised_on), a.raised_on)
    detected = [e for e in targets if e.fault in first_alert]
    misses = [e for e in targets if e.fault not in first_alert]
    delays = [(first_alert[e.fault] - e.first_day).days for e in detected]

    building_years = len(bench.codes) * years(split)
    true_alerts, false_alarms = kinds.count("true"), kinds.count("false")
    judged = true_alerts + false_alarms
    precision = true_alerts / judged if judged else None
    recall = len(detected) / len(targets) if targets else None
    f1 = 2 * precision * recall / (precision + recall) if precision and recall else 0.0

    def recall_of(group: list[Event]) -> dict:
        found = sum(e.fault in first_alert for e in group)
        return {"events": len(group), "detected": found, "recall": round(found / len(group), 3) if group else None}

    return {
        "split": split,
        "building_years": round(building_years, 2),
        "events": len(targets),
        "detected": len(detected),
        "misses": len(misses),
        "misses_per_building_year": round(len(misses) / building_years, 3),
        "alerts": len(mine),
        "true_alerts": true_alerts,
        "other_anomaly_alerts": kinds.count("other"),
        "false_alarms": false_alarms,
        "false_alarms_per_building_year": round(false_alarms / building_years, 3),
        "precision": None if precision is None else round(precision, 3),
        "cases": cases,
        "case_precision": round(cases["true"] / (cases["true"] + cases["false"]), 3)
        if cases["true"] + cases["false"]
        else None,
        "recall": None if recall is None else round(recall, 3),
        "f1": round(f1, 3),
        "delay_days": {
            "median": statistics.median(delays) if delays else None,
            "p90": sorted(delays)[int(0.9 * (len(delays) - 1))] if delays else None,
        },
        "recall_by_type": {k: recall_of([e for e in targets if e.type == k]) for k in TARGETS},
        "recall_by_size": {
            bucket(lo): recall_of([e for e in targets if lo <= e.rel_size < hi]) for lo, hi in SIZE_BUCKETS
        },
        "missed": [
            {
                "fault": e.fault,
                "type": e.type,
                "first_day": e.first_day.isoformat(),
                "days": len(e.days),
                "rel_size": round(e.rel_size, 3),
            }
            for e in sorted(misses, key=lambda e: -e.rel_size)
        ],
        "alerts_bridging_unjudged_days": sum(bool(a.unassessed) for a in mine),
        "false_alarm_list": [a.as_dict() for a, k in zip(mine, kinds, strict=True) if k == "false"],
    }


CREEP = "AFTER_HOURS_BASELOAD_CREEP"


def fault_days(bench: Benchmark) -> dict[str, tuple[str, str, set[dt.date]]]:
    """Every fault: building, type and every day it changed consumption (working days too)."""
    kinds = {f["id"]: f["type"] for f in bench.faults()}
    t = bench.truth[bench.truth["fault"] != ""]
    return {fault: (g["building"].iloc[0], kinds[fault], set(g["day"])) for fault, g in t.groupby("fault")}


def score_creep(bench: Benchmark, alerts: list[Alert], split: str) -> dict:
    """AFTER_HOURS_BASELOAD_CREEP: an alert is true if its span overlaps a baseload creep's days, other if it
    overlaps only another fault's (lights left on raise the night load too), false otherwise. Events are the
    creep faults, by their first affected day; consecutive weekly alerts about the same thing are one case."""
    faults = fault_days(bench)
    mine = sorted(
        (a for a in alerts if a.type == CREEP and split_of(a.first_day) == split),
        key=lambda a: (a.building, a.first_day),
    )

    def about(a: Alert) -> tuple[str, str | None]:
        hits = [(f, kind) for f, (b, kind, days) in faults.items() if b == a.building and days & a.days()]
        creep_hit = next((f for f, kind in hits if kind == "baseload_creep"), None)
        return ("true", creep_hit) if creep_hit else (("other", hits[0][0]) if hits else ("false", None))

    labels = [about(a) for a in mine]
    cases = {"true": 0, "other": 0, "false": 0}
    for i, (a, (kind, fault)) in enumerate(zip(mine, labels, strict=True)):
        prev = mine[i - 1] if i else None
        continues = (
            prev is not None
            and prev.building == a.building
            and labels[i - 1] == (kind, fault)
            and (a.first_day - prev.last_day).days <= CASE_GAP_DAYS
        )
        cases[kind] += not continues
    first_alert: dict[str, dt.date] = {}
    for a, (kind, fault) in zip(mine, labels, strict=True):
        if kind == "true":
            first_alert[fault] = min(first_alert.get(fault, a.raised_on), a.raised_on)
    for a in alerts:  # an alert from an earlier split can detect this split's creep too
        if a.type == CREEP:
            for f, (b, kind, days) in faults.items():
                if kind == "baseload_creep" and b == a.building and days & a.days():
                    first_alert[f] = min(first_alert.get(f, a.raised_on), a.raised_on)
    targets = {f: v for f, v in faults.items() if v[1] == "baseload_creep" and split_of(min(v[2])) == split}
    detected = [f for f in targets if f in first_alert]
    delays = [(first_alert[f] - min(targets[f][2])).days for f in detected]
    building_years = len(bench.codes) * years(split)
    sizes = {f["id"]: f["size"] for f in bench.faults()}
    return {
        "split": split,
        "events": len(targets),
        "detected": len(detected),
        "recall": round(len(detected) / len(targets), 3) if targets else None,
        "cases": cases,
        "false_cases_per_building_year": round(cases["false"] / building_years, 3),
        "case_precision": round(cases["true"] / (cases["true"] + cases["false"]), 3)
        if cases["true"] + cases["false"]
        else None,
        "delay_days": {"median": statistics.median(delays) if delays else None, "max": max(delays) if delays else None},
        "missed": [
            {"fault": f, "percent_per_week": sizes[f], "days": len(targets[f][2])}
            for f in targets
            if f not in first_alert
        ],
        "false_alarm_list": [a.as_dict() for a, (k, _) in zip(mine, labels, strict=True) if k == "false"],
    }
