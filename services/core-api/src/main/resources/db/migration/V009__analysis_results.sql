-- Applying analysis results once per job, candidates, and the watchdog's bookkeeping (ADR-0005).
ALTER TABLE analysis_job
    ADD COLUMN last_requested_at TIMESTAMPTZ,
    ADD COLUMN result_key        TEXT,
    ADD COLUMN result_sha256     TEXT CHECK (result_sha256 ~ '^[0-9a-f]{64}$'),
    ADD COLUMN model_version     TEXT,
    ADD COLUMN model_status      TEXT CHECK (model_status IN ('FITTED', 'INSUFFICIENT_TRAINING_DATA')),
    ADD COLUMN cv_rmse           NUMERIC(8, 4),
    ADD COLUMN nmbe              NUMERIC(8, 4),
    ADD COLUMN low_confidence    BOOLEAN;
UPDATE analysis_job SET last_requested_at = created_at;
ALTER TABLE analysis_job ALTER COLUMN last_requested_at SET NOT NULL;
CREATE INDEX analysis_job_watchdog_idx ON analysis_job (last_requested_at) WHERE status = 'QUEUED';

-- One row per job whose result was applied: the deduplication key for completion messages (not the SQS
-- message id: a retried job produces a new message).
CREATE TABLE applied_job_result (
    job_id      UUID PRIMARY KEY REFERENCES analysis_job (id),
    applied_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE anomaly_candidate (
    id            UUID PRIMARY KEY,
    job_id        UUID NOT NULL REFERENCES analysis_job (id),
    building_id   UUID NOT NULL REFERENCES building (id),
    type          TEXT NOT NULL CHECK (type IN ('NON_WORKING_DAY_HIGH_USAGE')),
    first_day     DATE NOT NULL,
    last_day      DATE NOT NULL,
    actual_kwh    NUMERIC(14, 3) NOT NULL,
    expected_kwh  NUMERIC(14, 3) NOT NULL,
    excess_kwh    NUMERIC(14, 3) NOT NULL,
    score         NUMERIC(10, 4) NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (first_day <= last_day),
    -- The same weekend found again (e.g. one job per meter) updates the figures instead of a second candidate.
    UNIQUE (building_id, type, first_day, last_day)
);
