-- Phase 6e-2: AFTER_HOURS_BASELOAD_CREEP (docs/analytics.md §3, ANA-04) becomes a case type, and its verification is
-- deferred: recorded as DEFERRED with its reason, no analysis job, the case closable as unverified at once.

-- V009/V013's type checks were unnamed: found by their definition.
DO $$
DECLARE c record;
BEGIN
    FOR c IN SELECT conrelid::regclass AS tbl, conname FROM pg_constraint
             WHERE conrelid IN ('anomaly_candidate'::regclass, 'anomaly_case'::regclass) AND contype = 'c'
               AND pg_get_constraintdef(oid) LIKE '%NON_WORKING_DAY_HIGH_USAGE%'
    LOOP
        EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', c.tbl, c.conname);
    END LOOP;
END $$;
ALTER TABLE anomaly_candidate ADD CONSTRAINT anomaly_candidate_type_check
    CHECK (type IN ('NON_WORKING_DAY_HIGH_USAGE', 'AFTER_HOURS_BASELOAD_CREEP'));
ALTER TABLE anomaly_case ADD CONSTRAINT anomaly_case_type_check
    CHECK (type IN ('NON_WORKING_DAY_HIGH_USAGE', 'AFTER_HOURS_BASELOAD_CREEP', 'DATA_QUALITY'));

ALTER TABLE verification ADD COLUMN deferral_reason TEXT;
DO $$
DECLARE c record;
BEGIN
    FOR c IN SELECT conname FROM pg_constraint
             WHERE conrelid = 'verification'::regclass AND contype = 'c'
               AND pg_get_constraintdef(oid) LIKE '%''SCHEDULED''::text, ''RUNNING''::text%'
    LOOP
        EXECUTE format('ALTER TABLE verification DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;
ALTER TABLE verification ADD CONSTRAINT verification_status_check
    CHECK (status IN ('SCHEDULED', 'RUNNING', 'COMPLETED', 'STALE', 'FAILED', 'DEFERRED'));
ALTER TABLE verification ADD CONSTRAINT verification_deferral_check
    CHECK ((status = 'DEFERRED') = (deferral_reason IS NOT NULL));
-- A deferred verification has no baseline and never a job, like a data-quality one.
ALTER TABLE verification DROP CONSTRAINT verification_subject_check;
ALTER TABLE verification ADD CONSTRAINT verification_subject_check
    CHECK ((case_type = 'DATA_QUALITY') = (meter_id IS NOT NULL)
       AND (case_type = 'DATA_QUALITY' OR status = 'DEFERRED') = (baseline_from IS NULL));
ALTER TABLE verification DROP CONSTRAINT verification_job_check;
ALTER TABLE verification ADD CONSTRAINT verification_job_check
    CHECK (CASE WHEN case_type = 'DATA_QUALITY' OR status = 'DEFERRED' THEN job_id IS NULL
                ELSE (status = 'SCHEDULED') = (job_id IS NULL) END);

ALTER TABLE notification DROP CONSTRAINT notification_kind_check;
ALTER TABLE notification ADD CONSTRAINT notification_kind_check
    CHECK (kind IN ('CASE_ASSIGNED', 'SLA_APPROACHING', 'SLA_BREACHED', 'IMPORT_FAILED', 'JOB_FAILED',
                    'VERIFICATION_RESULT', 'VERIFICATION_DEFERRED'));
