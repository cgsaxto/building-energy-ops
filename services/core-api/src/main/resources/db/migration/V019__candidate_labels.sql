-- CASE-07 / ANA-05: how a case dismissal labelled the candidate. A candidate's days are kept out of baseline
-- training unless it was labelled FALSE_POSITIVE (the consumption was normal after all). Labels also feed the
-- Phase 6 evaluation.
ALTER TABLE anomaly_candidate
    ADD COLUMN label       TEXT CHECK (label IN ('FALSE_POSITIVE', 'EXPECTED_ACTIVITY', 'DATA_ISSUE')),
    ADD COLUMN labelled_at TIMESTAMPTZ;
CREATE INDEX anomaly_candidate_building_days_idx ON anomaly_candidate (building_id, first_day, last_day);
