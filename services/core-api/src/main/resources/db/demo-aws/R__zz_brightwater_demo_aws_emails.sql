-- AWS SES sandbox override for the Brightwater demo staff directory (ADR-0011, ADR-0022).
-- Loaded ONLY in AWS deployments via:
--   SPRING_FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/demo,classpath:db/demo-aws
-- Runs strictly after R__brightwater_demo.sql (Flyway sorts repeatable migrations by description)
-- so local Compose and NotificationIT keep @brightwater.example unchanged, while AWS replaces
-- undeliverable .example addresses with Amazon SES mailbox simulator addresses matching
-- infra/aws/keycloak/realm-energyops.json.

UPDATE staff_member
SET email = 'success+' || username || '@simulator.amazonses.com'
WHERE subject IN (
    '0192a000-0000-7000-8000-000000020001',
    '0192a000-0000-7000-8000-000000020002',
    '0192a000-0000-7000-8000-000000020003',
    '0192a000-0000-7000-8000-000000020004',
    '0192a000-0000-7000-8000-000000020005'
);
