"""Walk-forward detection over a benchmark, the way the platform runs it (docs/analytics.md §3, §5).

For every non-working day, as its file arrives, core-api creates one detection job: the evaluation window is
the run of non-working days up to that day (Sunday re-evaluates Saturday), the training window the 8 weeks
before it, reaching back up to 16 weeks until it holds 4 usable non-working days (DetectionWindows). Days of
every earlier candidate are excluded from training (ANA-05): nobody dismisses false positives here, which is the
conservative case. Each job goes through ``detection.run``, the
worker's own code, with a manifest and extract shaped like core-api's.

Candidates of consecutive jobs on the same run (Saturday-Sunday, then Saturday-Monday on a bank holiday) are one
**alert**, as they would be one case. It is raised the morning after the job's last evaluated day.
"""

from __future__ import annotations

import datetime as dt
from dataclasses import asdict, dataclass

from analytics import detection

from evaluation.data import BuildingData, manifest

TRAINING_WEEKS = 8
MAX_TRAINING_WEEKS = 16  # AnalysisProperties.maxTrainingWeeks
MIN_NON_WORKING_TRAINING_DAYS = 4  # AnalysisProperties.minNonWorkingTrainingDays
MAX_EXTENSION_DAYS = 6  # DetectionWindows.MAX_EXTENSION_DAYS
DEFAULTS = {  # AnalysisProperties
    "rel_threshold": 0.1,
    "abs_threshold_kwh": 15.0,
    "min_hours_above": 0,
    "min_consecutive_days": 2,
    "min_complete_share": 0.9,
    "min_training_weeks": 4,
    # AFTER_HOURS_BASELOAD_CREEP (6e): chosen on the development split, other faults counted against the budget.
    "creep_weeks": 8,
    "creep_min_rise": 0.075,
    "creep_max_step_share": 0.5,
}
FIRST_JOB = dt.date(2025, 1, 1)


@dataclass
class Alert:
    building: str
    first_day: dt.date
    last_day: dt.date
    raised_on: dt.date  # the morning the case would open
    excess_kwh: float
    score: float
    unassessed: tuple[str, ...] = ()  # inside the span, not judged (INCOMPLETE_DATA)
    type: str = "NON_WORKING_DAY_HIGH_USAGE"

    def days(self) -> set[dt.date]:
        n = (self.last_day - self.first_day).days + 1
        return {self.first_day + dt.timedelta(days=i) for i in range(n)}

    def as_dict(self) -> dict:
        return {k: v.isoformat() if isinstance(v, dt.date) else v for k, v in asdict(self).items()}


@dataclass
class BuildingRun:
    code: str
    alerts: list[Alert]
    jobs: int
    low_confidence_jobs: int


def run_start(b: BuildingData, day: dt.date) -> dt.date:
    start = day
    for _ in range(MAX_EXTENSION_DAYS):
        if not b.non_working(start - dt.timedelta(days=1)):
            break
        start -= dt.timedelta(days=1)
    return start


def training_window(b: BuildingData, start: dt.date, excluded: set[dt.date]) -> tuple[dt.date, dt.date]:
    """DetectionWindows.training: extended a week at a time until it holds enough usable non-working days."""
    to = start - dt.timedelta(days=1)
    for weeks in range(TRAINING_WEEKS, MAX_TRAINING_WEEKS + 1):
        first = start - dt.timedelta(weeks=weeks)
        days = (first + dt.timedelta(days=i) for i in range((to - first).days + 1))
        if sum(b.non_working(d) and d not in excluded for d in days) >= MIN_NON_WORKING_TRAINING_DAYS:
            break
    return first, to


def walk(
    b: BuildingData,
    parameters: dict | None = None,
    first: dt.date = FIRST_JOB,
    last: dt.date | None = None,
    separate_non_working: bool = True,
    model: str = "TOWT",
    location: tuple[float, float] | None = None,
    record: dict | None = None,
    *,
    robust: bool = False,
    robust_config=None,
    gbm_parameters: dict | None = None,
    integrity_guard: bool = False,
    integrity_config=None,
    integrity_records: list[dict] | None = None,
) -> BuildingRun:
    """``separate_non_working``: the TOWT variant (towt.temperature_groups); ``model``/``location``: the
    baseline (analytics.baseline.choose), LIGHTGBM being the ADR-0012 challenger. ``record``: filled with each
    evaluated non-working day's latest judgement (date -> actual, expected, flagged), for the report's charts.
    ``robust``/``integrity_guard``: optional M1 defense hooks passed straight through to ``detection.run``."""
    # A None value removes the default: e.g. creep_max_step_share None runs the creep detector without its step
    # condition, as a manifest without that parameter would.
    p = {k: v for k, v in {**DEFAULTS, **(parameters or {})}.items() if v is not None}
    last = last or max(b.dates)
    excluded: set[dt.date] = set()
    alerts: list[Alert] = []
    jobs = low = 0
    day = first
    while day <= last:
        if b.non_working(day):
            start = run_start(b, day)
            training = training_window(b, start, excluded)
            data = b.extract(training[0], day, excluded)
            job = manifest(b.code, training, (start, day), data, p)
            diag: dict | None = {} if (integrity_guard and integrity_records is not None) else None
            result = detection.run(
                job,
                data,
                "evaluation",
                separate_non_working=separate_non_working,
                model=model,
                location=location,
                robust=robust,
                robust_config=robust_config,
                gbm_parameters=gbm_parameters,
                integrity_guard=integrity_guard,
                integrity_config=integrity_config,
                integrity_out=diag,
            )
            jobs += 1
            if diag is not None and integrity_records is not None:
                integrity_records.append({"building": b.code, "day": day.isoformat(), **diag})
            if record is not None:
                for d in result["evaluated_days"]:
                    record[dt.date.fromisoformat(d["date"])] = d
            low += bool(result["low_confidence"])
            for c in result["candidates"]:
                first_day = dt.date.fromisoformat(c["first_day"])
                last_day = dt.date.fromisoformat(c["last_day"])
                if c["type"] == "NON_WORKING_DAY_HIGH_USAGE":  # creep spans weeks: never excluded (core-api)
                    excluded |= {first_day + dt.timedelta(days=i) for i in range((last_day - first_day).days + 1)}
                same = next((a for a in alerts if a.first_day == first_day and a.type == c["type"]), None)
                if same:  # the same run, re-evaluated with one more day: still one case
                    same.last_day, same.excess_kwh, same.score = last_day, c["excess_kwh"], c["score"]
                    same.unassessed = tuple(c["unassessed_days"])
                else:
                    alerts.append(
                        Alert(
                            b.code,
                            first_day,
                            last_day,
                            day + dt.timedelta(days=1),
                            c["excess_kwh"],
                            c["score"],
                            tuple(c["unassessed_days"]),
                            c["type"],
                        )
                    )
        day += dt.timedelta(days=1)
    return BuildingRun(b.code, alerts, jobs, low)
