-- Comments on a case (CASE-08). Append-only like the history: a correction is a new comment.
CREATE TABLE case_comment (
    id              UUID PRIMARY KEY,
    seq             BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    case_id         UUID NOT NULL REFERENCES anomaly_case (id),
    author_subject  TEXT NOT NULL REFERENCES staff_member (subject),
    body            TEXT NOT NULL CHECK (length(btrim(body)) BETWEEN 1 AND 4000),
    at              TIMESTAMPTZ NOT NULL
);
CREATE INDEX case_comment_case_idx ON case_comment (case_id, seq);

REVOKE UPDATE, DELETE, TRUNCATE ON case_comment FROM energyops_app;
CREATE TRIGGER case_comment_append_only
    BEFORE UPDATE OR DELETE ON case_comment
    FOR EACH ROW EXECUTE FUNCTION forbid_case_event_changes();
CREATE TRIGGER case_comment_no_truncate
    BEFORE TRUNCATE ON case_comment
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_case_event_changes();
