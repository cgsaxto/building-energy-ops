-- Verification jobs share the analysis job pipeline (ADR-0005): outbox, SQS, apply-once results, watchdog.
-- For them, training is the normal baseline and evaluation the reporting period (docs/analytics.md §4).
ALTER TABLE analysis_job DROP CONSTRAINT analysis_job_kind_check;
ALTER TABLE analysis_job ADD CONSTRAINT analysis_job_kind_check CHECK (kind IN ('DETECTION', 'VERIFICATION'));
