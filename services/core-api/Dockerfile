# syntax=docker/dockerfile:1
# Build context: repository root. The jar packages ../../contracts for runtime validation of analysis results
# (ADR-0021), so the repository layout is reproduced under /src.
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src/services/core-api
# Resolve dependencies in their own cached layer.
COPY services/core-api/.mvn .mvn
COPY services/core-api/mvnw services/core-api/pom.xml ./
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q dependency:go-offline
COPY contracts /src/contracts
COPY services/core-api/src src
# Tests run in CI, not in the image build. Maven skips a missing resource directory silently, so the build
# fails explicitly if the contracts didn't make it into the jar.
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q -Dmaven.test.skip=true package \
 && jar tf target/core-api-*.jar | grep -q 'contracts/analysis/result.schema.json' \
 && java -Djarmode=tools -jar target/core-api-*.jar extract --layers --launcher --destination /extracted

FROM eclipse-temurin:25-jre
ARG GIT_SHA=unknown
ENV GIT_SHA=${GIT_SHA} JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
RUN useradd --system --uid 10001 --no-create-home coreapi
WORKDIR /app
# Official AWS RDS eu-west-1 CA bundle for JDBC sslmode=verify-full (no effect on local Compose).
COPY --chmod=0644 infra/aws/certs/rds-eu-west-1-bundle.pem /etc/ssl/certs/aws-rds-eu-west-1-bundle.pem
# Spring Boot layers, least to most frequently changing, so rebuilds reuse cached layers.
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
USER coreapi
EXPOSE 8080
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
