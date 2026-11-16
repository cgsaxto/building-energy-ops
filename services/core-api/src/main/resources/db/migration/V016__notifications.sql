-- Outgoing emails (module: notification, NOT-01). Event listeners add one row per item and recipient; a
-- scheduled sender groups pending rows by recipient and group key into one email each, e.g. every case one
-- import opened for one building. source_key makes a redelivered event add nothing.
CREATE TABLE notification (
    id                 UUID PRIMARY KEY,
    kind               TEXT NOT NULL CHECK (kind IN ('CASE_ASSIGNED', 'SLA_APPROACHING', 'SLA_BREACHED',
                                                     'IMPORT_FAILED', 'JOB_FAILED')),
    recipient_subject  TEXT NOT NULL,
    recipient_email    TEXT,
    group_key          TEXT NOT NULL,
    source_key         TEXT NOT NULL UNIQUE,
    payload            JSONB NOT NULL,
    status             TEXT NOT NULL CHECK (status IN ('PENDING', 'SENT', 'SKIPPED', 'FAILED')),
    attempts           INT NOT NULL DEFAULT 0,
    last_error         TEXT,
    created_at         TIMESTAMPTZ NOT NULL,
    sent_at            TIMESTAMPTZ,
    CHECK (status <> 'SKIPPED' OR recipient_email IS NULL)
);
CREATE INDEX notification_pending_idx ON notification (recipient_subject, group_key) WHERE status = 'PENDING';
