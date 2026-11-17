-- BLD-06: a building's planned activities (e.g. a Saturday event). Their hours are expected to look like a working
-- day's (occupied profile) and are kept out of baseline training; they don't change SLA working days (ADR-0010).
CREATE TABLE planned_activity (
    id          UUID PRIMARY KEY,
    building_id UUID NOT NULL REFERENCES building (id),
    starts_at   TIMESTAMPTZ NOT NULL,
    ends_at     TIMESTAMPTZ NOT NULL,
    note        TEXT NOT NULL CHECK (length(btrim(note)) BETWEEN 1 AND 500),
    created_by  TEXT,
    created_at  TIMESTAMPTZ NOT NULL,
    CHECK (ends_at > starts_at),
    CHECK (ends_at - starts_at <= interval '14 days')
);
CREATE INDEX planned_activity_building_idx ON planned_activity (building_id, starts_at);
