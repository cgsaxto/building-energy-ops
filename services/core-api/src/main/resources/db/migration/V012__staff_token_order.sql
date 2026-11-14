-- ADR-0022: a staff row is only ever refreshed from a token issued no earlier than the one it holds, so a slow
-- request carrying an older token can't overwrite newer data (e.g. an old email address or a revoked role).
-- NULL: seeded and not yet refreshed from any token.
ALTER TABLE staff_member ADD COLUMN token_issued_at TIMESTAMPTZ;
