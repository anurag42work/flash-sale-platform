# syntax=docker/dockerfile:1
# One Dockerfile for every Spring Boot service (step 2.8, improved in step 3.1). Build from the repo root:
#   docker build -f deploy/Dockerfile --build-arg SERVICE=order-service --build-arg PORT=8083 -t flashsale/order-service .
# Multi-arch (both CPU types in one image tag, as CI does from step 3.2):
#   docker buildx build --platform linux/amd64,linux/arm64 -f deploy/Dockerfile --build-arg SERVICE=... --build-arg PORT=... .
# deploy/compose.yml passes SERVICE and PORT for each service.
#
# Multi-arch without emulation: the build stage runs on the BUILDER's CPU ($BUILDPLATFORM), because a jar is the
# same bytecode on every CPU. The runtime stage (one per target platform) has no RUN step, only COPY, so building
# linux/arm64 on an amd64 machine (laptop, GitHub runner) needs no QEMU and costs seconds, not a slow emulated Maven.

# Where the service jar comes from (decision 011 section 10):
#   jar-maven    (default) compile it here with Maven: laptop, CI stack job, VM manual-deploy.sh.
#   jar-prebuilt copy the jar the CI test job built and tested (Deploy workflow): no Maven, so no download from
#                Maven Central in the image build (4 deploys failed on its "429 Too Many Requests", 2026-12-01/13).
#                Needs a build context named "jars" holding <service>/target/<service>-*.jar.
# BuildKit only builds the stages the final image needs, so the unused one costs nothing.
ARG JAR_FROM=jar-maven

# ---- jar-maven: compile one module (and the modules it needs, e.g. common-lib) ----
# Maven comes with the image (step 4.4, build/maven-image). Before, ./mvnw downloaded Maven from Maven Central in
# every build, and that wget failed on GitHub runners 3 times on 2026-12-01 (decision 011 section 9).
# Keep the version in step with .mvn/wrapper/maven-wrapper.properties (laptop + CI tests use the wrapper).
FROM --platform=$BUILDPLATFORM maven:3.9.16-eclipse-temurin-21 AS jar-maven
ARG SERVICE
WORKDIR /src
COPY . .
# The cache mount keeps ~/.m2 (the dependencies) between builds on the same machine, so the 2nd..5th service build
# doesn't download everything again. It is not part of the image (and empty on a fresh GitHub runner).
RUN --mount=type=cache,target=/root/.m2 \
    test -n "$SERVICE" || { echo "build arg SERVICE is required" >&2; exit 1; }; \
    mvn -q -B -pl "$SERVICE" -am -DskipTests package \
 && cp "$(ls "$SERVICE"/target/"$SERVICE"-*.jar | grep -v '\.original$' | head -n 1)" /app.jar

# ---- jar-prebuilt: the jar from the "jars" build context (.dockerignore hides target/ in the main context) ----
# The wildcard must match exactly one file: Spring Boot's leftover is named *.jar.original, so it doesn't match.
FROM scratch AS jar-prebuilt
ARG SERVICE
COPY --from=jars ${SERVICE}/target/${SERVICE}-*.jar /app.jar

# ---- the chosen jar ----
FROM ${JAR_FROM} AS jar

# ---- layers: split the jar (same for both sources) ----
FROM --platform=$BUILDPLATFORM maven:3.9.16-eclipse-temurin-21 AS build
COPY --from=jar /app.jar /app.jar
# Spring Boot layered jar -> 4 folders, from "changes almost never" to "changes every commit":
#   dependencies (third-party jars), spring-boot-loader, snapshot-dependencies (our common-lib), application (our code)
# --launcher keeps the loader, so the app starts with JarLauncher from the unpacked folders.
RUN java -Djarmode=tools -jar /app.jar extract --layers --launcher --destination /layers

# ---- run: only a JRE and the layers ----
# Alpine, not the Ubuntu-based 21-jre: smaller, and busybox wget is there for HEALTHCHECK (the Ubuntu JRE image
# has neither wget nor curl). docs/decisions/011-docker-images.md.
FROM eclipse-temurin:21-jre-alpine
# Port of this service (8081..8084, gateway 8080). Spring reads PORT as server.port (application.yml), and the
# HEALTHCHECK below uses it, so both always agree.
ARG PORT=8080
ENV PORT=${PORT}
WORKDIR /app
# One COPY per layer, least-changing first: a code change rebuilds and re-pushes only the last (small) layer,
# and the VM pulls only that layer. The ~60 MB of dependencies stay cached on both sides.
COPY --from=build /layers/dependencies/ ./
COPY --from=build /layers/spring-boot-loader/ ./
COPY --from=build /layers/snapshot-dependencies/ ./
COPY --from=build /layers/application/ ./
# Not root, as a number: a hole in the app then can't change the image or read root-only files. Numeric uid needs
# no adduser RUN in this stage (that would need emulation for the other CPU type). Files stay root-owned and
# read-only for the app.
USER 10001:10001
# Heap = 70 % of the container's memory limit (CLAUDE.md); the rest is metaspace, threads, buffers.
# Exit on OutOfMemoryError so Docker restarts a clean JVM instead of leaving a broken one running.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError"
EXPOSE ${PORT}
# Readiness = the app can serve (its DB / Kafka connections are up). The image checks itself, so `docker run`,
# compose (depends_on: service_healthy) and the CI start test (3.2) all read the same status.
# start-interval: check every 2 s while starting, so a dependent container starts as soon as this one is ready.
HEALTHCHECK --interval=10s --timeout=5s --start-period=90s --start-interval=2s --retries=6 \
  CMD wget -qO- "http://localhost:${PORT}/actuator/health/readiness" > /dev/null || exit 1
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
