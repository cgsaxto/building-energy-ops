-- Staff directory (module: staff, ADR-0022) and building assignments (module: buildings, BLD-04, ADR-0007).

-- People the platform can assign and notify, provisioned from their access tokens. Rows are never deleted:
-- case history refers to them.
CREATE TABLE staff_member (
    subject       TEXT PRIMARY KEY,                -- the identity provider's "sub"
    username      TEXT NOT NULL UNIQUE,
    display_name  TEXT,
    email         TEXT,
    roles         TEXT[] NOT NULL DEFAULT '{}',    -- realm roles from the latest token
    last_seen_at  TIMESTAMPTZ                      -- NULL: seeded, never logged in
);

-- Which facility managers look after which building. The application checks the assignee is a
-- FACILITY_MANAGER when an assignment is made.
CREATE TABLE building_assignment (
    building_id  UUID NOT NULL REFERENCES building (id),
    subject      TEXT NOT NULL REFERENCES staff_member (subject),
    assigned_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (building_id, subject)
);
CREATE INDEX building_assignment_subject_idx ON building_assignment (subject);
