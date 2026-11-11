-- Analysis jobs (module: analysis; ADR-0004, ADR-0005, ADR-0021). Inputs are written to S3 under jobs/{id}/
-- before the job is announced; results and candidates are added in Phase 3b-2b.
CREATE TABLE analysis_job (
    id                  UUID PRIMARY KEY,
    kind                TEXT NOT NULL CHECK (kind IN ('DETECTION')),
    building_id         UUID NOT NULL REFERENCES building (id),
    training_from       DATE NOT NULL,
    training_to         DATE NOT NULL,
    evaluation_from     DATE NOT NULL,
    evaluation_to       DATE NOT NULL,
    status              TEXT NOT NULL CHECK (status IN ('QUEUED', 'COMPLETED', 'FAILED')),
    attempts            INT NOT NULL DEFAULT 1,
    parameters          JSONB NOT NULL,
    manifest_key        TEXT NOT NULL,
    extract_key         TEXT NOT NULL,
    extract_sha256      TEXT NOT NULL CHECK (extract_sha256 ~ '^[0-9a-f]{64}$'),
    extract_rows        INT NOT NULL CHECK (extract_rows >= 0),
    triggered_by_batch  UUID REFERENCES import_batch (id),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at        TIMESTAMPTZ,
    failure_reason      TEXT,
    version             BIGINT NOT NULL DEFAULT 0,
    CHECK (training_to < evaluation_from AND evaluation_from <= evaluation_to)
);
CREATE INDEX analysis_job_queued_idx ON analysis_job (created_at) WHERE status = 'QUEUED';
CREATE INDEX analysis_job_building_idx ON analysis_job (building_id, evaluation_from);
