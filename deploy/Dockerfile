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

# ---- build: compile one module (and the modules it needs, e.g. common-lib), then split the jar into layers ----
FROM --platform=$BUILDPLATFORM eclipse-temurin:21-jdk AS build
# unzip: without it ./mvnw downloads the Maven .tar.gz instead of the .zip, and the pinned SHA-256 in
# .mvn/wrapper/maven-wrapper.properties (the zip's) no longer matches -> "Failed to validate Maven distribution".
RUN apt-get update && apt-get install -y --no-install-recommends unzip && rm -rf /var/lib/apt/lists/*
ARG SERVICE
WORKDIR /src
COPY . .
# The cache mount keeps ~/.m2 (dependencies + the Maven download) between builds, so the 2nd..5th service
# build doesn't download everything again. It is not part of the image.
RUN --mount=type=cache,target=/root/.m2 \
    test -n "$SERVICE" || { echo "build arg SERVICE is required" >&2; exit 1; }; \
    sh ./mvnw -q -B -pl "$SERVICE" -am -DskipTests package \
 && cp "$(ls "$SERVICE"/target/"$SERVICE"-*.jar | grep -v '\.original$' | head -n 1)" /app.jar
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
