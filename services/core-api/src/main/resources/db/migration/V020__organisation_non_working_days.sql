-- BLD-05: organisation non-working days (e.g. a Christmas shutdown), on top of weekends and Irish public holidays
-- (ADR-0010). They count for SLAs and for every building's expected consumption alike.
CREATE TABLE organisation_non_working_day (
    day         DATE PRIMARY KEY,
    note        TEXT NOT NULL CHECK (length(btrim(note)) BETWEEN 1 AND 200),
    created_by  TEXT,
    created_at  TIMESTAMPTZ NOT NULL
);
