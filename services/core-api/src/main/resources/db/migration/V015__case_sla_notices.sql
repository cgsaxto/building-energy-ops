-- SLA notices already announced (docs/case-lifecycle.md, working-day SLAs): one per case, SLA, due date and
-- notice, so the daily job can run again, or on several instances, without announcing twice. A reopened case's
-- new resolve date gets notices of its own.
CREATE TABLE case_sla_notice (
    case_id   UUID NOT NULL REFERENCES anomaly_case (id),
    sla       TEXT NOT NULL CHECK (sla IN ('ACKNOWLEDGE', 'RESOLVE')),
    due_on    DATE NOT NULL,
    notice    TEXT NOT NULL CHECK (notice IN ('APPROACHING', 'BREACHED')),
    noticed_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (case_id, sla, due_on, notice)
);
