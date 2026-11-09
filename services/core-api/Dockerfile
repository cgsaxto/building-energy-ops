# syntax=docker/dockerfile:1
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
# Resolve dependencies in their own cached layer.
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q dependency:go-offline
COPY src src
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q -DskipTests package \
 && java -Djarmode=tools -jar target/core-api-*.jar extract --layers --launcher --destination /extracted

FROM eclipse-temurin:25-jre
ARG GIT_SHA=unknown
ENV GIT_SHA=${GIT_SHA} JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
RUN useradd --system --uid 10001 --no-create-home coreapi
WORKDIR /app
# Spring Boot layers, least to most frequently changing, so rebuilds reuse cached layers.
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
USER coreapi
EXPOSE 8080
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
