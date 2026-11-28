-- The days a verification judged (UI-03): each day of the fault and reporting periods with the actual and the
-- normal baseline the analysis used, so the case's before/after chart shows the verification's own numbers rather
-- than detection's expectations (a different model and floor). Written with the result; verifications completed
-- before this migration have none.
CREATE TABLE verification_day (
    verification_id UUID NOT NULL REFERENCES verification (id),
    day             DATE NOT NULL,
    period          TEXT NOT NULL,
    complete        BOOLEAN NOT NULL,
    actual_kwh      NUMERIC(14, 3),
    expected_kwh    NUMERIC(14, 3),
    excess_kwh      NUMERIC(14, 3),
    avoided_kwh     NUMERIC(14, 3),
    CONSTRAINT verification_day_pkey PRIMARY KEY (verification_id, day),
    CONSTRAINT verification_day_period_check CHECK (period IN ('FAULT', 'REPORTING'))
);
