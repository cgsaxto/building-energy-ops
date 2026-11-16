-- Configuration audit (module: audit, AUD-01). Append-only for the application role and, by trigger, for everyone.
CREATE TABLE audit_entry (
    id             UUID PRIMARY KEY,
    seq            BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    at             TIMESTAMPTZ NOT NULL,
    actor_subject  TEXT,                     -- NULL: the system
    action         TEXT NOT NULL,            -- e.g. BUILDING_CREATED, FACILITY_MANAGER_ASSIGNED
    entity_type    TEXT NOT NULL,            -- e.g. BUILDING
    entity_id      TEXT NOT NULL,
    details        JSONB NOT NULL DEFAULT '{}',
    source_key     TEXT NOT NULL UNIQUE      -- the event it records, so a redelivered event adds nothing
);

REVOKE UPDATE, DELETE, TRUNCATE ON audit_entry FROM energyops_app;
CREATE FUNCTION forbid_audit_changes() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'audit_entry is append-only (AUD-01)';
END;
$$;
CREATE TRIGGER audit_entry_append_only
    BEFORE UPDATE OR DELETE ON audit_entry
    FOR EACH ROW EXECUTE FUNCTION forbid_audit_changes();
CREATE TRIGGER audit_entry_no_truncate
    BEFORE TRUNCATE ON audit_entry
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_audit_changes();
