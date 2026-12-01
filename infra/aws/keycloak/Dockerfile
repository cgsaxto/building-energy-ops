# syntax=docker/dockerfile:1
# Build context: repository root.
# Hardened AWS Keycloak 26 image for ECS Fargate:
# - Pre-builds Quarkus for PostgreSQL and health endpoints (`kc.sh build`) so Fargate runs
#   `start --optimized --import-realm` (never `start-dev`) with fast, immutable startup.
# - Bundles the secret-free AWS realm (infra/aws/keycloak/realm-energyops.json); client secrets
#   and CONSOLE_ORIGIN are expanded at startup via -Dkeycloak.migration.replace-placeholders=true.
# - Bundles the official AWS RDS eu-west-1 CA certificate for JDBC sslmode=verify-full.
FROM quay.io/keycloak/keycloak:26.8.2 AS builder
ENV KC_DB=postgres \
    KC_HEALTH_ENABLED=true
RUN /opt/keycloak/bin/kc.sh build && mkdir -p /opt/keycloak/data/import

FROM quay.io/keycloak/keycloak:26.8.2
COPY --from=builder --chown=1000:0 /opt/keycloak/ /opt/keycloak/
COPY --chown=1000:0 --chmod=0644 infra/aws/keycloak/realm-energyops.json /opt/keycloak/data/import/realm-energyops.json
COPY --chmod=0644 infra/aws/certs/rds-eu-west-1-bundle.pem /etc/ssl/certs/aws-rds-eu-west-1-bundle.pem
ENTRYPOINT ["/opt/keycloak/bin/kc.sh"]
CMD ["start", "--optimized", "--import-realm"]
