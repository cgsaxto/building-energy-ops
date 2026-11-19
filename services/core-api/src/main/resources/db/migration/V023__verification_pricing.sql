-- Phase 5b-2: savings priced with the tariff valid on each day (BLD-03), at the day rate as for case severity,
-- and annualised over the organisation calendar's affected days (docs/analytics.md §4.3). NULL without a
-- tariff, or when savings are NOT_ESTIMABLE.
ALTER TABLE verification
    ADD COLUMN avoided_eur             NUMERIC(14, 2),
    ADD COLUMN avoided_kg_co2          NUMERIC(14, 2),
    ADD COLUMN affected_days_per_year  INT,
    ADD COLUMN annual_kwh              NUMERIC(14, 1),
    ADD COLUMN annual_eur              NUMERIC(14, 2),
    ADD COLUMN annual_kg_co2           NUMERIC(14, 1),
    -- Who resolved the case, to be told the result (NOT-01).
    ADD COLUMN assignee_subject        TEXT;

-- NOT-01: the verification result is emailed too.
ALTER TABLE notification DROP CONSTRAINT notification_kind_check;
ALTER TABLE notification ADD CONSTRAINT notification_kind_check
    CHECK (kind IN ('CASE_ASSIGNED', 'SLA_APPROACHING', 'SLA_BREACHED', 'IMPORT_FAILED', 'JOB_FAILED',
                    'VERIFICATION_RESULT'));
