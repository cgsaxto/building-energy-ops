-- ADR-0020 "Resends and republications": the same bytes may be imported again only as an explicitly
-- newer source version. Uniqueness therefore moves from the content hash alone to (hash, source version).
ALTER TABLE import_batch ADD COLUMN source_as_of_explicit BOOLEAN NOT NULL DEFAULT false;

DROP INDEX import_batch_successful_sha_uidx;
CREATE UNIQUE INDEX import_batch_successful_sha_version_uidx ON import_batch (file_sha256, source_as_of)
    WHERE status IN ('COMPLETED', 'COMPLETED_WITH_REJECTIONS');
