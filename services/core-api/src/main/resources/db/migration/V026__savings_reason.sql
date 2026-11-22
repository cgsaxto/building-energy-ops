-- docs/analytics.md §4.3: why savings are NOT_ESTIMABLE. FAULT_NOT_RECOVERED: recovery was NOT_RECOVERED or
-- WORSENED, so there is no saving to report yet; NOT_APPLICABLE: a data-quality case, which saves no energy.
-- NULL for estimable savings, and for verifications recorded before this column existed.
ALTER TABLE verification
    ADD COLUMN savings_reason TEXT,
    ADD CONSTRAINT verification_savings_reason_values
        CHECK (savings_reason IN ('NO_VALID_BASELINE', 'NO_FAULT_DAYS', 'INSUFFICIENT_DATA', 'FAULT_NOT_RECOVERED',
                                  'NOT_APPLICABLE')),
    ADD CONSTRAINT verification_savings_reason_status
        CHECK (savings_reason IS NULL OR savings_status = 'NOT_ESTIMABLE');
