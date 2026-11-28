-- Verification reports (module: reports, VER-07, ADR-0024): one PDF per analysed, completed verification, kept in
-- S3 under reports/. The row says where, and the file's SHA-256, which every download is checked against.
CREATE TABLE verification_report (
    verification_id UUID NOT NULL REFERENCES verification (id),
    case_id         UUID NOT NULL REFERENCES anomaly_case (id),
    object_key      TEXT NOT NULL,
    sha256          TEXT NOT NULL,
    size_bytes      INT NOT NULL,
    generated_at    TIMESTAMPTZ NOT NULL,
    CONSTRAINT verification_report_pkey PRIMARY KEY (verification_id),
    CONSTRAINT verification_report_object_key_key UNIQUE (object_key),
    CONSTRAINT verification_report_sha256_check CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT verification_report_size_check CHECK (size_bytes > 0)
);
CREATE INDEX verification_report_case_idx ON verification_report (case_id);
