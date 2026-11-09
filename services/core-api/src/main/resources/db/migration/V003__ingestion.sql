-- Import batches and revisioned interval readings (module: ingestion; ADR-0006, ADR-0009, ADR-0019).

CREATE SEQUENCE import_batch_seq;

CREATE TABLE import_batch (
    id                          UUID PRIMARY KEY,
    batch_seq                   BIGINT NOT NULL UNIQUE DEFAULT nextval('import_batch_seq'),
    source                      TEXT NOT NULL CHECK (source IN ('SCHEDULED', 'UPLOAD')),
    original_filename           TEXT NOT NULL,
    file_sha256                 TEXT NOT NULL CHECK (file_sha256 ~ '^[0-9a-f]{64}$'),
    size_bytes                  BIGINT NOT NULL CHECK (size_bytes >= 0),
    s3_key                      TEXT NOT NULL,
    source_as_of                TIMESTAMPTZ NOT NULL,
    received_at                 TIMESTAMPTZ NOT NULL,
    submitted_by                TEXT NOT NULL,
    status                      TEXT NOT NULL CHECK (status IN
                                    ('RECEIVED', 'COMPLETED', 'COMPLETED_WITH_REJECTIONS', 'FAILED', 'DUPLICATE')),
    format                      TEXT CHECK (format IN ('HDF', 'GENERIC')),
    attempts                    INT NOT NULL DEFAULT 0,
    claimed_until               TIMESTAMPTZ,    -- worker lease (ADR-0020)
    finished_at                 TIMESTAMPTZ,
    duplicate_of                UUID REFERENCES import_batch (id),
    failure_reason              TEXT,
    rows_data                   INT,
    rows_accepted               INT,
    rows_rejected               INT,
    rows_rejected_counted       INT,
    rows_exempt_ambiguous       INT,
    rows_ignored_export         INT,
    rows_duplicate_identical    INT,
    rows_new                    INT,
    rows_unchanged              INT,
    rows_confirmed              INT,
    rows_revised                INT,
    rows_superseded_on_arrival  INT,
    rejections                  JSONB,          -- first 1000 rejections: line, reason, detail
    rejections_by_reason        JSONB,
    version                     BIGINT NOT NULL DEFAULT 0
);
-- The same file is applied at most once; failed files may be retried (ADR-0009).
CREATE UNIQUE INDEX import_batch_successful_sha_uidx ON import_batch (file_sha256)
    WHERE status IN ('COMPLETED', 'COMPLETED_WITH_REJECTIONS');
CREATE INDEX import_batch_pending_idx ON import_batch (batch_seq) WHERE status = 'RECEIVED';

CREATE TABLE meter_reading (
    meter_id        UUID NOT NULL REFERENCES meter (id),
    interval_start  TIMESTAMPTZ NOT NULL CHECK (extract(epoch FROM interval_start)::bigint % 1800 = 0),
    revision        INT NOT NULL CHECK (revision >= 1),
    kwh             NUMERIC(14, 6) NOT NULL CHECK (kwh >= 0),
    quality         TEXT NOT NULL CHECK (quality IN ('ACTUAL', 'ESTIMATED')),
    quality_rank    SMALLINT NOT NULL,
    source_as_of    TIMESTAMPTZ NOT NULL,     -- copied from the batch for index-only precedence
    batch_seq       BIGINT NOT NULL,          -- copied from the batch
    batch_id        UUID NOT NULL REFERENCES import_batch (id),
    PRIMARY KEY (meter_id, interval_start, revision),
    UNIQUE (meter_id, interval_start, batch_seq),
    CHECK ((quality = 'ACTUAL' AND quality_rank = 2) OR (quality = 'ESTIMATED' AND quality_rank = 1))
);
CREATE INDEX meter_reading_precedence_idx
    ON meter_reading (meter_id, interval_start, quality_rank DESC, source_as_of DESC, batch_seq DESC);

-- Readings are never updated or deleted (ADR-0006): no privilege for the app role, and a trigger for everyone.
REVOKE UPDATE, DELETE, TRUNCATE ON meter_reading FROM energyops_app;

CREATE FUNCTION forbid_reading_changes() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'meter_reading is append-only (ADR-0006)';
END;
$$;
CREATE TRIGGER meter_reading_append_only
    BEFORE UPDATE OR DELETE ON meter_reading
    FOR EACH ROW EXECUTE FUNCTION forbid_reading_changes();
CREATE TRIGGER meter_reading_no_truncate
    BEFORE TRUNCATE ON meter_reading
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_reading_changes();

-- The only read path for analysis: one effective row per meter and interval.
CREATE VIEW meter_reading_current AS
SELECT DISTINCT ON (meter_id, interval_start)
       meter_id, interval_start, revision, kwh, quality, source_as_of, batch_seq, batch_id
FROM meter_reading
ORDER BY meter_id, interval_start, quality_rank DESC, source_as_of DESC, batch_seq DESC;
