-- Per-meter data-quality findings (DQ-01; module: ingestion). One row per meter, type and day, so the
-- same gap reported by several imports is recorded and announced once. Cases are opened from the
-- DataQualityIssueFound event in Phase 4.
CREATE TABLE data_quality_finding (
    id              UUID PRIMARY KEY,
    meter_id        UUID NOT NULL REFERENCES meter (id),
    type            TEXT NOT NULL CHECK (type IN ('MISSING_INTERVALS', 'FLATLINE', 'ESTIMATED_STREAK')),
    day             DATE NOT NULL,          -- Europe/Dublin local day (a streak's first day)
    detail          JSONB NOT NULL,
    first_batch_id  UUID NOT NULL REFERENCES import_batch (id),
    found_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (meter_id, type, day)
);
CREATE INDEX data_quality_finding_day_idx ON data_quality_finding (day);
