# syntax=docker/dockerfile:1
# NELA back end. One image for two containers: nela-api and nela-worker (the Spring profile
# selects the role). Build context: repository root (needs api/openapi.yaml and backend/).
# invoice-core comes from ERIKA's repository as the named build context "invoice-core"
# (ADR 0003):  docker build --build-context invoice-core=<path> -f infra/docker/backend.Dockerfile .

FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY --from=invoice-core . invoice-core/
COPY api/ api/
COPY backend/gradlew backend/settings.gradle.kts backend/build.gradle.kts backend/gradle.properties backend/
COPY backend/gradle/ backend/gradle/
COPY backend/nela-calc/build.gradle.kts backend/nela-calc/
COPY backend/nela-api/build.gradle.kts backend/nela-api/
WORKDIR /src/backend
ENV GRADLE_OPTS="-Dorg.gradle.daemon=false"
RUN --mount=type=cache,target=/root/.gradle ./gradlew -Pnela.invoiceCoreDir=/src/invoice-core dependencies -q > /dev/null
COPY backend/nela-calc/src/ nela-calc/src/
COPY backend/nela-api/src/ nela-api/src/
ARG NELA_VERSION=dev
ENV NELA_VERSION=${NELA_VERSION}
RUN --mount=type=cache,target=/root/.gradle ./gradlew -Pnela.invoiceCoreDir=/src/invoice-core :nela-api:bootJar -x test \
 && java -Djarmode=tools -jar nela-api/build/libs/nela-api-*.jar extract --layers --launcher --destination /extracted

FROM eclipse-temurin:21-jre AS runtime
# Security updates from Ubuntu on every build (the CI image scan fails on fixed HIGH/CRITICAL findings), and
# Tesseract with German for suggesting amount and date from photographed receipts (CE-08, worker only).
# /usr/bin/pebble ships with the base image (Canonical's service manager, not a package, never used here) and
# carries Go standard-library CVEs, so it is removed.
RUN apt-get update \
 && apt-get upgrade -y --no-install-recommends \
 && apt-get install -y --no-install-recommends tesseract-ocr tesseract-ocr-deu \
 && rm -rf /var/lib/apt/lists/* \
 && rm -f /usr/bin/pebble
RUN groupadd --system nela && useradd --system --gid nela --home /app nela
WORKDIR /app
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
ARG NELA_VERSION=dev
ENV NELA_VERSION=${NELA_VERSION} \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
USER nela
EXPOSE 8080 8081
# SPRING_PROFILES_ACTIVE must be set to "api" or "worker" (plus an environment profile).
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
