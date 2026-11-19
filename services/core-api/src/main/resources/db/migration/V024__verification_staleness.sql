-- VER-06: a verification made stale by revised readings is superseded by a re-run over the same periods.
ALTER TABLE verification ADD COLUMN supersedes UUID REFERENCES verification (id);
CREATE UNIQUE INDEX verification_superseded_once ON verification (supersedes) WHERE supersedes IS NOT NULL;
