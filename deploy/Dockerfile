# syntax=docker/dockerfile:1
# One Dockerfile for every Spring Boot service (step 2.8; improved on Day 3). Build from the repo root:
#   docker build -f deploy/Dockerfile --build-arg SERVICE=order-service -t flashsale/order-service .
# deploy/compose.yml does this for each service. Base images are multi-arch, so the same file builds
# linux/arm64 on the Oracle VM and linux/amd64 on a laptop.

# ---- build: compile one module (and the modules it needs, e.g. common-lib) with the Maven wrapper ----
FROM eclipse-temurin:21-jdk AS build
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

# ---- run: only a JRE and the jar ----
FROM eclipse-temurin:21-jre-alpine
# Not root: a hole in the app then can't change the image or read root-only files.
RUN addgroup -S app && adduser -S -G app -u 10001 app
WORKDIR /app
COPY --from=build /app.jar /app/app.jar
USER app
# Heap = 70 % of the container's memory limit (CLAUDE.md); the rest is metaspace, threads, buffers.
# Exit on OutOfMemoryError so Docker restarts a clean JVM instead of leaving a broken one running.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
