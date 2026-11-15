-- Cases (module: cases, docs/case-lifecycle.md, CASE-01..07, AUD-01).

-- EN-<year>-<nnnn>, numbered per calendar year of opening (Europe/Dublin).
CREATE TABLE case_reference_counter (
    year         INT PRIMARY KEY,
    last_number  INT NOT NULL CHECK (last_number > 0)
);

CREATE TABLE anomaly_case (
    id                UUID PRIMARY KEY,
    reference         TEXT NOT NULL UNIQUE,
    building_id       UUID NOT NULL REFERENCES building (id),
    meter_id          UUID REFERENCES meter (id),
    type              TEXT NOT NULL CHECK (type IN ('NON_WORKING_DAY_HIGH_USAGE', 'DATA_QUALITY')),
    state             TEXT NOT NULL CHECK (state IN ('OPEN', 'ASSIGNED', 'INVESTIGATING', 'MONITORING', 'VERIFIED',
                                                     'CLOSED', 'DISMISSED')),
    severity          TEXT NOT NULL CHECK (severity IN ('LOW', 'MEDIUM', 'HIGH')),
    assignee_subject  TEXT REFERENCES staff_member (subject),
    opened_at         TIMESTAMPTZ NOT NULL,
    ack_due_on        DATE NOT NULL,
    resolve_due_on    DATE NOT NULL,
    acknowledged_at   TIMESTAMPTZ,
    root_cause        TEXT CHECK (root_cause IN ('HVAC_SCHEDULE', 'HVAC_FAULT', 'LIGHTING_SCHEDULE',
                                                 'EQUIPMENT_LEFT_ON', 'OCCUPANCY_CHANGE', 'METER_OR_DATA', 'OTHER')),
    root_cause_note   TEXT,
    action_taken      TEXT,
    resolved_at       TIMESTAMPTZ,
    dismiss_reason    TEXT CHECK (dismiss_reason IN ('FALSE_POSITIVE', 'EXPECTED_ACTIVITY', 'DATA_ISSUE')),
    closing_note      TEXT,
    reopen_count      INT NOT NULL DEFAULT 0 CHECK (reopen_count >= 0),
    extensions        INT NOT NULL DEFAULT 0 CHECK (extensions BETWEEN 0 AND 2),
    unverified        BOOLEAN NOT NULL DEFAULT false,
    version           BIGINT NOT NULL DEFAULT 0,          -- optimistic locking (ETag, Phase 4c)
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- The subject: the building for consumption anomalies, the meter for data quality (CASE-01).
    CHECK ((type = 'DATA_QUALITY') = (meter_id IS NOT NULL)),
    -- OPEN means unassigned; every later state except a dismissal straight from OPEN has an assignee.
    CHECK (state <> 'OPEN' OR assignee_subject IS NULL),
    CHECK (state IN ('OPEN', 'DISMISSED') OR assignee_subject IS NOT NULL),
    CHECK (state <> 'DISMISSED' OR dismiss_reason IS NOT NULL),
    CHECK (state NOT IN ('MONITORING', 'VERIFIED', 'CLOSED') OR root_cause IS NOT NULL)
);

-- CASE-01: one open case per subject and type.
CREATE UNIQUE INDEX anomaly_case_one_open_per_subject
    ON anomaly_case (building_id, type, meter_id) NULLS NOT DISTINCT
    WHERE state NOT IN ('CLOSED', 'DISMISSED');
CREATE INDEX anomaly_case_assignee_idx ON anomaly_case (assignee_subject) WHERE state NOT IN ('CLOSED', 'DISMISSED');

-- What a case was opened from and what was added to it later. The cases module's own table: it doesn't write into
-- analysis' or ingestion's. Unique per source, so a redelivered event adds nothing.
CREATE TABLE case_occurrence (
    id            UUID PRIMARY KEY,
    case_id       UUID NOT NULL REFERENCES anomaly_case (id),
    source        TEXT NOT NULL CHECK (source IN ('ANOMALY_CANDIDATE', 'DATA_QUALITY_FINDING')),
    source_id     UUID NOT NULL,
    first_day     DATE NOT NULL,
    last_day      DATE NOT NULL,
    excess_kwh    NUMERIC(14, 3),         -- anomaly candidates only
    est_cost_eur  NUMERIC(12, 2),         -- anomaly candidates only: excess at the tariff's day rate
    finding_type  TEXT,                   -- data-quality findings only
    detected_at   TIMESTAMPTZ NOT NULL,
    CHECK (first_day <= last_day),
    UNIQUE (source, source_id)
);
CREATE INDEX case_occurrence_case_idx ON case_occurrence (case_id);

-- AUD-01: history, append-only for the application role and, by trigger, for everyone.
CREATE TABLE case_event (
    id             UUID PRIMARY KEY,
    seq            BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,  -- history order, also within one transaction
    case_id        UUID NOT NULL REFERENCES anomaly_case (id),
    kind           TEXT NOT NULL,          -- OPENED, ASSIGN, ACKNOWLEDGE, ..., OCCURRENCE_ADDED, REASSIGNED
    from_state     TEXT,
    to_state       TEXT NOT NULL,
    actor_subject  TEXT,                   -- NULL: the system
    details        JSONB NOT NULL DEFAULT '{}',
    at             TIMESTAMPTZ NOT NULL
);
CREATE INDEX case_event_case_idx ON case_event (case_id, seq);

REVOKE UPDATE, DELETE, TRUNCATE ON case_event FROM energyops_app;

CREATE FUNCTION forbid_case_event_changes() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'case_event is append-only (AUD-01)';
END;
$$;
CREATE TRIGGER case_event_append_only
    BEFORE UPDATE OR DELETE ON case_event
    FOR EACH ROW EXECUTE FUNCTION forbid_case_event_changes();
CREATE TRIGGER case_event_no_truncate
    BEFORE TRUNCATE ON case_event
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_case_event_changes();
