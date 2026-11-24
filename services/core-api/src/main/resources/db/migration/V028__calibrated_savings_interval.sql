-- Phase 6c-2 (docs/analytics.md §4.3): avoided_ci_low_kwh/avoided_ci_high_kwh are the calibrated 90 % interval,
-- the day-block bootstrap interval with its half-widths times the split-conformal ci_scale. The raw bootstrap
-- interval and the scale are kept beside it. NULL unless savings are ESTIMATED, and for earlier verifications.
ALTER TABLE verification
    ADD COLUMN avoided_bootstrap_ci_low_kwh  NUMERIC(14, 3),
    ADD COLUMN avoided_bootstrap_ci_high_kwh NUMERIC(14, 3),
    ADD COLUMN ci_scale                      NUMERIC(6, 3);
