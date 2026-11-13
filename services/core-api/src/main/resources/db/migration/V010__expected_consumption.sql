-- Hourly expected consumption and its 95 % prediction interval, as computed by the most recent analysis that
-- covered the hour (docs/analytics.md §2). Written when a result is applied; read by the consumption API.
-- Detection jobs evaluate non-working days only, so working days have no rows until verification (Phase 5).
CREATE TABLE expected_consumption (
    building_id     UUID NOT NULL REFERENCES building (id),
    hour_start      TIMESTAMPTZ NOT NULL CHECK (EXTRACT(EPOCH FROM hour_start)::BIGINT % 3600 = 0),
    -- The job whose result this row holds. Job ids are UUIDv7, so a later job has a greater id: an hour is
    -- only overwritten by a newer job (more data, e.g. after a building's second meter file arrived), never by
    -- a late or redelivered result of an older one.
    job_id          UUID NOT NULL REFERENCES analysis_job (id),
    expected_kwh    NUMERIC(14, 4) NOT NULL,
    lower_kwh       NUMERIC(14, 4) NOT NULL,
    upper_kwh       NUMERIC(14, 4) NOT NULL,
    low_confidence  BOOLEAN NOT NULL,
    PRIMARY KEY (building_id, hour_start),
    CHECK (lower_kwh <= expected_kwh AND expected_kwh <= upper_kwh)
);
