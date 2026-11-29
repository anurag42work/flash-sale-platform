# Decision 009: Running the whole platform on the Oracle VM (first version)

**Status:** accepted (step 2.8; Day 3 replaces the build and deploy part with GitHub Actions) · **Scope:** `deploy/`, `scripts/vm/`

## Problem
The laptop can't run 5 JVMs + Postgres + Redis + Kafka (Docker is capped at 3 GB). The VM can (2 ARM cores,
12 GB). We need images for linux/arm64, one file that starts everything with memory limits, secrets that never
touch git, and a repeatable way to deploy until CI/CD exists.

## 1. One shared Dockerfile with `ARG SERVICE` (chosen) vs one Dockerfile per service
- All five services build the same way (multi-module Maven → fat jar → JRE), so one file means one place for
  fixes. A real one already came up: the Maven wrapper needs `unzip`, or it downloads the `.tar.gz` and fails the
  pinned zip checksum.
- Per-service files only pay off when the services differ (native image, extra OS packages). Then split.

## 2. Image contents
| Choice | Why | Alternative |
|---|---|---|
| Build stage `eclipse-temurin:21-jdk` + `./mvnw` | Same Maven version as everywhere (wrapper, SHA-256 pinned) | `maven:3.9-…` image: one more version to keep in sync |
| BuildKit cache mount for `~/.m2` | The 2nd..5th build on the VM reuses downloaded dependencies | No cache: every build downloads everything again |
| Runtime `eclipse-temurin:21-jre-alpine` (multi-arch, arm64 checked) | Small JRE, has busybox `wget` for the healthcheck. Measured: gateway image 391 MB. **The JRE has 49 modules, not the whole JDK:** `jdk.random` is missing, which crashed payment-service on the first VM deploy (`RandomGenerator.getDefault()`; fixed with `java.util.Random`). Tests run on a full JDK and can't catch this, hence the CI smoke start (todo) | Distroless (no shell or wget, healthchecks need another way); JDK image (bigger, has every module) |
| Non-root user (uid 10001) | A bug in the app can't modify the image or read root-only files | root (the default) |
| `-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError` | Heap follows the container limit (checked: 512 MiB limit → 360 MiB max heap); a JVM out of memory is restarted clean | Fixed `-Xmx` per service: must be kept in sync with `mem_limit` by hand |
| `.dockerignore` excludes `.env`, `keys/`, `*.pem`, `.git`, `target/` | Secrets can never end up in an image layer; a smaller build context | None: everything in the repo folder is sent to the build |

## 3. Build on the VM (chosen for now) vs build elsewhere and pull from a registry
- On the VM: no registry, no ARM emulation, and the plan's intended first step. The cost is slow builds on 2 cores
  (run one at a time), and build tools and caches live on the production machine.
- Day 3: GitHub Actions builds arm64 images and pushes them to a registry; the VM only pulls. That's the
  long-term answer.

## 4. Secrets: generated on the VM on the first deploy (chosen)
- `manual-deploy.sh` adds missing passwords to `/opt/flashsale/.env` (`openssl rand -hex 24`) and creates the JWT
  key pair in `/opt/flashsale/keys` (`600` / `700`). It never changes an existing value: Postgres creates the
  roles with these passwords on its first start only, and a new JWT key would log everyone out.
- `${VAR:?}` in compose refuses to start when a secret is missing.
- auth-service runs with the key owner's uid/gid (from `.env`), so it can read the `600` private key.
- **Alternative:** typing secrets by hand (error-prone, often weak), or a secrets manager (Vault, OCI Vault):
  stronger, but more parts than this single VM needs today.

## 5. Network exposure: only the gateway, only on 127.0.0.1 (chosen)
- catalog, order and payment trust `X-User-*` headers and have unauthenticated `/internal/**`, so they must be
  unreachable. Infra (Postgres, Redis, Kafka) is published nowhere.
- Docker-published ports skip the host firewall, so `127.0.0.1:8080:8080` rather than `8080:8080`. You reach it
  through an SSH tunnel now, and through Nginx on 443 from Day 3.

## 6. Memory limits (starting points; measure with `docker stats`)
postgres 1 GB, kafka 1 GB (heap 512 MB), redis 128 MB, auth 512 MB, catalog 640 MB, order 640 MB, payment 512 MB,
gateway 512 MB: about 5 GB, leaving room for Day 4 observability and builds. Measured on the VM after the first
successful deploy (2026-11-29, idle, right after the e2e flow): kafka 465 MiB / 1 GiB, order 246 / 640, catalog 233 / 640,
payment 234 / 512, auth 227 / 512, gateway 180 / 512, postgres 111 / 1024, redis 4 / 128: about 1.66 GiB in total. Load
tests (Day 4) will show the real peaks.

## 7. Start order: `depends_on` with `service_healthy` + readiness healthchecks (chosen)
- Services start once Postgres/Kafka report healthy, and the gateway once Redis and auth do. Healthchecks use
  `/actuator/health/readiness`, so "healthy" means the app can serve.
- **Alternative:** start everything at once and rely on retries. That works too (Spring retries connections), but
  it gives noisy logs and makes it harder to see that a deploy is done.
