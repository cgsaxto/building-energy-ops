"""Writes the Grafana dashboards of the local stack (NFR-05, docs/observability.md) as JSON.

    python3 infra/compose/grafana/dashboards.py

Two dashboards: the data pipeline (imports, analysis jobs, queues, worker) and cases with the API. Colours: one
series hue where a panel shows one thing; the status palette (good / warning / serious / critical) only where a
colour means a state, always with its name beside it.
"""

import json
from pathlib import Path

OUT = Path(__file__).parent / "dashboards"
DS = {"type": "prometheus", "uid": "prometheus"}
GOOD, WARNING, SERIOUS, CRITICAL, NEUTRAL = "#1b7a3d", "#9a6700", "#d9731e", "#c62828", "#5b6874"
QUIET = "transparent"  # a tile at rest has no fill: colour appears only when a state needs attention
SERIES = "#257de0"

_id = 0


def _next() -> int:
    global _id
    _id += 1
    return _id


def target(expr: str, legend: str = "", instant: bool = False) -> dict:
    return {"datasource": DS, "expr": expr, "legendFormat": legend, "instant": instant, "range": not instant}


def panel(kind: str, title: str, grid: tuple[int, int, int, int], targets: list[dict], description: str = "",
          unit: str = "short", **extra) -> dict:
    x, y, w, h = grid
    for i, t in enumerate(targets):
        t["refId"] = chr(ord("A") + i)
    p = {
        "id": _next(), "type": kind, "title": title, "description": description, "datasource": DS,
        "gridPos": {"x": x, "y": y, "w": w, "h": h}, "targets": targets,
        "fieldConfig": {"defaults": {"unit": unit, "color": {"mode": "fixed", "fixedColor": SERIES}}, "overrides": []},
        "options": {},
    }
    if kind == "timeseries":
        p["fieldConfig"]["defaults"]["custom"] = {"lineWidth": 2, "fillOpacity": 10, "showPoints": "never",
                                                  "spanNulls": False}
        p["fieldConfig"]["defaults"]["color"] = {"mode": "palette-classic"}
        p["options"] = {"legend": {"displayMode": "list", "placement": "bottom", "showLegend": True},
                        "tooltip": {"mode": "multi", "sort": "desc"}}
    if kind == "stat":
        # One series: the title names it, so the tile shows the value only. Several: each tile carries its name.
        named = any("{{" in t.get("legendFormat", "") for t in targets)
        p["options"] = {"colorMode": "background", "graphMode": "none",
                        "textMode": "value_and_name" if named else "value",
                        "reduceOptions": {"calcs": ["lastNotNull"], "fields": "", "values": False}}
        p["fieldConfig"]["defaults"]["thresholds"] = {"mode": "absolute", "steps": [{"color": QUIET, "value": None}]}
        p["fieldConfig"]["defaults"]["color"] = {"mode": "thresholds"}
    for key, value in extra.items():
        if key == "thresholds":
            p["fieldConfig"]["defaults"]["thresholds"] = {"mode": "absolute", "steps": value}
            p["fieldConfig"]["defaults"]["color"] = {"mode": "thresholds"}
        elif key == "overrides":
            p["fieldConfig"]["overrides"] = value
        elif key == "stack":
            p["fieldConfig"]["defaults"]["custom"]["stacking"] = {"mode": "normal", "group": "A"}
        elif key == "bars":
            p["fieldConfig"]["defaults"]["custom"].update({"drawStyle": "bars", "fillOpacity": 80, "lineWidth": 0})
        else:
            p[key] = value
    return p


def color(name: str, hue: str) -> dict:
    return {"matcher": {"id": "byName", "options": name},
            "properties": [{"id": "color", "value": {"mode": "fixed", "fixedColor": hue}}]}


def row(title: str, y: int) -> dict:
    return {"id": _next(), "type": "row", "title": title, "collapsed": False, "panels": [],
            "gridPos": {"x": 0, "y": y, "w": 24, "h": 1}}


def dashboard(uid: str, title: str, description: str, panels: list[dict]) -> dict:
    return {
        "uid": uid, "title": title, "description": description, "tags": ["energyops", "nfr-05"],
        "timezone": "Europe/Dublin", "schemaVersion": 41, "version": 1, "editable": False,
        "time": {"from": "now-24h", "to": "now"}, "refresh": "30s", "panels": panels,
        "templating": {"list": []}, "annotations": {"list": []},
    }


def pipeline() -> dict:
    ok_zero = [{"color": QUIET, "value": None}, {"color": CRITICAL, "value": 1}]
    return dashboard("energyops-pipeline", "Data pipeline",
                     "Meter imports, analysis jobs, their queues and the analytics worker (NFR-05).", [
        row("Imports", 0),
        panel("stat", "Import lag by building", (0, 1, 8, 6),
              [target("max by (building) (energyops_import_lag_seconds)", "{{building}}", instant=True)],
              "Age of the newest reading on each building's stalest meter. Daily files make 24-36 h normal.",
              unit="s", thresholds=[{"color": QUIET, "value": None}, {"color": WARNING, "value": 36 * 3600},
                                    {"color": CRITICAL, "value": 48 * 3600}]),
        panel("timeseries", "Import lag", (8, 1, 8, 6),
              [target("max by (building) (energyops_import_lag_seconds)", "{{building}}")], unit="s"),
        panel("timeseries", "Import batches finished, per hour", (16, 1, 8, 6),
              [target("sum by (outcome) (increase(energyops_import_batch_duration_seconds_count[1h]))",
                      "{{outcome}}")],
              "Completed, completed with rejected rows, failed, or a duplicate of an earlier file.",
              bars=True, stack=True,
              overrides=[color("COMPLETED", GOOD), color("COMPLETED_WITH_REJECTIONS", WARNING),
                         color("FAILED", CRITICAL), color("DUPLICATE", NEUTRAL)]),
        row("Analysis jobs", 7),
        panel("stat", "Stuck jobs", (0, 8, 4, 5),
              [target("max(energyops_analysis_jobs_stuck)", "stuck", instant=True)],
              "Queued past the watchdog's timeout (60 min). Should be 0.", thresholds=ok_zero),
        panel("stat", "Queued jobs", (4, 8, 4, 5),
              [target("max(energyops_analysis_jobs_queued)", "queued", instant=True)]),
        panel("timeseries", "Analysis job duration", (8, 8, 8, 5),
              [target("histogram_quantile(0.5, sum by (le, kind) (rate("
                      "energyops_analysis_job_duration_seconds_bucket{outcome=\"COMPLETED\"}[1h])))", "{{kind}} p50"),
               target("histogram_quantile(0.95, sum by (le, kind) (rate("
                      "energyops_analysis_job_duration_seconds_bucket{outcome=\"COMPLETED\"}[1h])))", "{{kind}} p95")],
              "From the job's creation to its result applied in core-api.", unit="s"),
        panel("timeseries", "Analysis jobs finished, per hour", (16, 8, 8, 5),
              [target("sum by (kind, outcome) (increase(energyops_analysis_job_duration_seconds_count[1h]))",
                      "{{kind}} {{outcome}}")], bars=True, stack=True),
        row("Queues and worker", 13),
        panel("stat", "Dead letters", (0, 14, 8, 5),
              [target("max by (queue) (energyops_sqs_dlq_messages)", "{{queue}}", instant=True)],
              "Messages that failed their retries. Should be 0.", thresholds=ok_zero),
        panel("stat", "Worker last polled", (8, 14, 4, 5),
              [target("time() - max(analytics_worker_last_poll_timestamp_seconds)", "seconds ago", instant=True)],
              "The worker long-polls every 10 s; over 2 min means it is stuck.", unit="s",
              thresholds=[{"color": QUIET, "value": None}, {"color": CRITICAL, "value": 120}]),
        panel("timeseries", "Worker requests, per 5 min", (12, 14, 12, 5),
              [target("sum by (kind, outcome) (increase(analytics_worker_jobs_total[5m]))",
                      "{{kind}} {{outcome}}")],
              "computed: a new result; reused: a result already stored (a redelivery); failed: left on the queue.",
              bars=True, stack=True),
    ])


def cases_and_api() -> dict:
    statuses = [("BREACHED", "Overdue", CRITICAL), ("DUE_TODAY", "Due today", SERIOUS),
                ("DUE_SOON", "Due soon", WARNING), ("ON_TRACK", "On track", GOOD), ("NONE", "Fixed, verifying", NEUTRAL)]
    stats = [panel("stat", label, (i * 5, 1, 5 if i < 4 else 4, 4),
                   [target(f"max(energyops_cases_open{{sla_status=\"{code}\"}})", label, instant=True)],
                   f"Open cases with SLA status {code} (docs/case-lifecycle.md).",
                   # Only the states that need someone get a fill; on track and verifying stay quiet.
                   thresholds=[{"color": QUIET, "value": None}]
                   + ([] if code in ("ON_TRACK", "NONE") else [{"color": hue, "value": 1}]))
             for i, (code, label, hue) in enumerate(statuses)]
    return dashboard("energyops-cases-api", "Cases and API",
                     "Open cases against their SLA, and core-api's requests and runtime (NFR-05).", [
        row("Open cases by SLA status", 0),
        *stats,
        panel("timeseries", "Open cases by SLA status", (0, 5, 24, 6),
              [target(f"max(energyops_cases_open{{sla_status=\"{code}\"}})", label) for code, label, _ in statuses],
              "Counted as the console's overview counts them: verified cases awaiting their close aren't open.",
              stack=True, overrides=[color(label, hue) for _, label, hue in statuses]),
        row("API", 11),
        panel("timeseries", "Requests per second", (0, 12, 8, 6),
              [target("sum by (status) (rate(http_server_requests_seconds_count{uri=~\"/api/.*\"}[5m]))",
                      "{{status}}")], unit="reqps"),
        panel("timeseries", "Request latency p95", (8, 12, 8, 6),
              [target("histogram_quantile(0.95, sum by (le, uri) (rate("
                      "http_server_requests_seconds_bucket{uri=~\"/api/.*\"}[5m])))", "{{uri}}")], unit="s"),
        panel("timeseries", "Server errors", (16, 12, 8, 6),
              [target("sum(rate(http_server_requests_seconds_count{uri=~\"/api/.*\", outcome=\"SERVER_ERROR\"}[5m]))"
                      " or vector(0)", "5xx per second")], "Responses with a 5xx status.", unit="reqps",
              overrides=[color("5xx per second", CRITICAL)]),
        row("Runtime", 18),
        panel("timeseries", "JVM heap used", (0, 19, 12, 6),
              [target("sum(jvm_memory_used_bytes{area=\"heap\"})", "used"),
               target("sum(jvm_memory_max_bytes{area=\"heap\"})", "max")], unit="bytes"),
        panel("timeseries", "Database connections", (12, 19, 12, 6),
              [target("max(hikaricp_connections_active)", "active"),
               target("max(hikaricp_connections_pending)", "waiting")]),
    ])


if __name__ == "__main__":
    OUT.mkdir(exist_ok=True)
    for name, board in (("pipeline.json", pipeline()), ("cases-api.json", cases_and_api())):
        (OUT / name).write_text(json.dumps(board, indent=2) + "\n", encoding="utf-8")
        print(f"wrote {OUT / name}: {len(board['panels'])} panels")
