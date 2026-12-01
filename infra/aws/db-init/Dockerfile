# syntax=docker/dockerfile:1
# Build context: repository root.
# One-off ECS Fargate task image that runs infra/compose/postgres/01-roles.sh against
# non-superuser RDS PostgreSQL 17 with mandatory TLS certificate verification (sslmode=verify-full).
FROM postgres:17-alpine
COPY --chmod=0755 infra/compose/postgres/01-roles.sh /usr/local/bin/01-roles.sh
COPY --chmod=0644 infra/aws/certs/rds-eu-west-1-bundle.pem /etc/ssl/certs/aws-rds-eu-west-1-bundle.pem
ENV PGSSLMODE=verify-full \
    PGSSLROOTCERT=/etc/ssl/certs/aws-rds-eu-west-1-bundle.pem
USER postgres
ENTRYPOINT ["/usr/local/bin/01-roles.sh"]
