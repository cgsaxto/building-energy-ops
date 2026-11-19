-- Data-quality cases are verified on their meter (docs/case-lifecycle.md): 7 consecutive complete, clean days.
-- Computed in core-api, so such a verification has no baseline period and no analysis job.
ALTER TABLE verification ADD COLUMN meter_id UUID REFERENCES meter (id);
ALTER TABLE verification ALTER COLUMN baseline_from DROP NOT NULL;
ALTER TABLE verification ALTER COLUMN baseline_to DROP NOT NULL;

-- V022's table checks were unnamed; find them by definition rather than by generated name.
DO $$
DECLARE c record;
BEGIN
    FOR c IN SELECT conname FROM pg_constraint
             WHERE conrelid = 'verification'::regclass AND contype = 'c'
               AND (pg_get_constraintdef(oid) LIKE '%baseline_to < reporting_from%'
                    OR pg_get_constraintdef(oid) LIKE '%job_id IS NULL%')
    LOOP
        EXECUTE format('ALTER TABLE verification DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;

ALTER TABLE verification ADD CONSTRAINT verification_periods_check
    CHECK ((baseline_to IS NULL OR baseline_to < reporting_from) AND reporting_from <= reporting_to);
ALTER TABLE verification ADD CONSTRAINT verification_subject_check
    CHECK ((case_type = 'DATA_QUALITY') = (meter_id IS NOT NULL)
       AND (case_type = 'DATA_QUALITY') = (baseline_from IS NULL));
-- An analysis verification has a job once it runs; a data-quality one never has.
ALTER TABLE verification ADD CONSTRAINT verification_job_check
    CHECK (CASE WHEN case_type = 'DATA_QUALITY' THEN job_id IS NULL
                ELSE (status = 'SCHEDULED') = (job_id IS NULL) END);
