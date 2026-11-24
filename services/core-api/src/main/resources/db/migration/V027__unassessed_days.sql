-- Phase 6b-3 (docs/analytics.md §3): a candidate's span (first_day..last_day) can include non-working days that
-- couldn't be judged (INCOMPLETE_DATA, e.g. the clock change's rejected HDF rows). They bridge the run but aren't
-- evidence: no kWh comes from them. Stored so that cases show which days in a span were actually judged.
ALTER TABLE anomaly_candidate ADD COLUMN unassessed_days DATE[] NOT NULL DEFAULT '{}';
ALTER TABLE case_occurrence ADD COLUMN unassessed_days DATE[] NOT NULL DEFAULT '{}';
