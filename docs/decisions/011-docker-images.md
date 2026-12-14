# Decision 011: Production images, resource limits and the Nginx proxy

**Status:** accepted (step 3.1) · **Scope:** `deploy/Dockerfile`, `deploy/compose.yml`, `deploy/nginx/`,
`scripts/vm/bootstrap.sh proxy`, gateway `server.forward-headers-strategy`

Builds on [decision 009](009-vm-deployment.md) (one shared Dockerfile, temurin JDK → JRE, non-root, heap 70 %).
This step gets the images ready for CI (step 3.2 builds them on GitHub and pushes them to a registry) and puts
HTTPS in front of the gateway.

## 1. Layered jar (chosen) vs fat jar
The build stage now runs `java -Djarmode=tools -jar app.jar extract --layers --launcher` and the runtime stage
copies the 4 layers, least-changing first. Measured on the catalog image (laptop, 2026-11-29):

| Layer | Size | Changes when |
|---|---|---|
| `dependencies` | 78.2 MB | a library version changes |
| `spring-boot-loader` | 696 kB | Spring Boot is upgraded |
| `snapshot-dependencies` | 4.1 kB | common-lib changes |
| `application` | 283 kB | every commit |

A normal code change re-pushes and re-pulls about **0.3 MB instead of ~79 MB** per service, because the registry
and the VM already have the other layers.
- **Alternative:** keep the fat jar (one `COPY`, one `java -jar`). It's simpler, but every deploy ships all
  dependencies again (5 services × ~79 MB through the VM's network).

## 2. Multi-arch without emulation: `FROM --platform=$BUILDPLATFORM` + no `RUN` in the runtime stage (chosen)
- A jar is the same bytecode on every CPU, so Maven runs once, natively, on the builder's CPU. The per-platform
  runtime stage only `COPY`s onto the arm64 or amd64 JRE base image.
- To make that possible the runtime stage has no `RUN` step: the user is `USER 10001:10001` (a number, no
  `adduser`). A `RUN` there would execute under QEMU for the other CPU type.
- Verified on the laptop (amd64): `docker buildx build --platform linux/amd64,linux/arm64` ran Maven only in
  `[linux/amd64 build]`; the arm64 stage was 4 `COPY`s. The arm64 image runs `java -version` (aarch64, Temurin
  21.0.13.1). The build took 117 s, of which 107 s was the first download of the arm64 JRE base image.
- **Alternative:** build everything per platform under QEMU (`docker/setup-qemu-action`). It works for any
  Dockerfile, but runs Maven emulated, typically several times slower.

## 3. `HEALTHCHECK` in the image (chosen) vs only in compose
- `ARG PORT` → `ENV PORT` (Spring reads it as `server.port`, so the app and the check always agree). The image
  checks `/actuator/health/readiness` with busybox `wget`. `--start-interval=2s` checks fast during startup, so
  `depends_on: service_healthy` lets the next container start as soon as this one is ready.
- `docker run`, compose and the CI start test (3.2, todo "start every built image once") read the same status.
  Compose keeps no per-service healthchecks any more.
- **Alternative:** healthcheck only in compose (as in 2.8). It's one fewer place, but `docker run` and CI would each
  need their own copy.

## 4. Runtime base `21-jre-alpine` (kept) vs the plan's `21-jre` (Ubuntu)
- The Ubuntu-based JRE image has no `wget` or `curl`. A `HEALTHCHECK` would then need an extra package (a `RUN` in
  the runtime stage, see 2) or a Java health client. Alpine has busybox `wget`, is smaller, and already ran on the
  VM (decision 009).
- **Trade-off:** Alpine uses musl instead of glibc. Temurin builds and tests a musl JDK, and nothing in our code
  depends on glibc. A native library that needs glibc would be a reason to switch.

## 5. CPU caps
`cpus` is a cap (CFS quota), not a reservation: an idle container leaves its share to the others, so the sum may
be above the 2 cores.

| Container | cpus | Why |
|---|---|---|
| Java services, Postgres | 1.5 | No single container can take both cores: at least half a core is always left for the OS, Nginx and SSH (so you can still log in during a load test). The JVM sees `ceil(1.5)` = 2 CPUs (checked: "Effective CPU Count: 2") |
| Kafka | 1.0 | Single broker, little traffic. It is the biggest container and shouldn't starve the services |
| Redis | 0.5 | Single-threaded, rate-limit buckets only |

- **Alternative:** no caps. Any container could then use 100 % of both cores, e.g. 5 JVMs starting at once, or a
  hot loop. It's simpler and slightly faster under light load, but one runaway container can make the VM
  unreachable.

## 6. Memory budget (2 OCPU / 12 GB VM)
| Group | Container | mem_limit | Measured idle (VM, 2026-11-29, after e2e) |
|---|---|---:|---:|
| Infra | postgres | 1024 MiB | 111 MiB |
| | redis | 128 MiB | 4 MiB |
| | kafka | 1024 MiB | 465 MiB |
| Services | auth-service | 512 MiB | 227 MiB |
| | catalog-service | 640 MiB | 233 MiB |
| | order-service | 640 MiB | 246 MiB |
| | payment-service | 512 MiB | 234 MiB |
| | gateway-service | 512 MiB | 180 MiB |
| **Stack total** | | **4992 MiB (~4.9 GiB)** | **~1.66 GiB** |
| Observability (step 4.1, `compose.obs.yml`) | prometheus | 512 MiB | 37 MiB (VM, 2026-11-30, just after first start) |
| | grafana | 384 MiB | 225 MiB (VM, 2026-11-30, just after first start) |
| | zipkin (step 4.2) | 448 MiB | 204 MiB (VM, 2026-11-30, few traces yet; laptop: ~320 MiB at the 50 000-span cap) |
| Day 4 tools total | prometheus + grafana + zipkin | 1344 MiB of the ~2 GiB reserved (~0.7 GiB left) | |
| Logs (step C1, decision 024) | loki | 384 MiB | 56.7 MiB (VM, 2026-12-14, ~40 min after the deploy) |
| | alloy | 192 MiB | 70.0 MiB (VM, same time, 13 containers followed) |
| **All limits after C1** | 13 containers | **6912 MiB (~6.75 GiB)** of 12 GiB | |
| Host | OS, dockerd, containerd, Nginx, sshd, fail2ban | ~1 GiB reserved | – |
| **Headroom** | page cache, bursts, a Day 4/5 container | **~4 GiB** | |

- The limits are ceilings for load, not today's use. Idle use is about a third of them, measured with
  `docker stats`. Step 3.1 VM run (~1 min after start, before e2e): ~1.53 GiB in total (kafka 304 MiB, services
  187-255 MiB each, postgres 98 MiB, redis 4 MiB).
- Step 4.1 VM run (2026-11-30, `docker stats` + `free -h`, idle shortly after the deploy): 8 app containers
  alone: host `used` 2.9 GiB, `available` 8.8 GiB (kafka 630 MiB, services 216-277 MiB, postgres 95 MiB, redis
  4 MiB). With Prometheus + Grafana (10 containers): `used` 3.1 GiB, `available` 8.5 GiB, swap 16 KiB. Grafana is at
  59 % of its 384 MiB limit right after start, so the plan's 256 MiB would have been too tight; watch it once the
  dashboards query several days of data.
- Step 4.2 VM run (2026-11-30, shortly after the deploy + one e2e order, 11 containers): host `used` 3.4 GiB,
  `available` 8.2 GiB, swap 8 KiB. zipkin 204 MiB, grafana 230 MiB (with the Zipkin datasource), prometheus 55 MiB, kafka
  628 MiB, services 226-274 MiB, postgres 101 MiB, redis 5 MiB.
- Before step C1 (VM, 2026-12-14, `docker stats` + `free -h`, 11 containers, quiet): kafka 698 MiB, zipkin 331 of 448
  MiB, catalog 320, order 302, payment 291, auth 275, grafana 251 of 384, gateway 242, postgres 222, prometheus 79,
  redis 5: **~3.3 GiB in containers**; host `used` 3.8 GiB, `available` 7.8 GiB, swap 16 KiB.
- After step C1 (VM, 2026-12-14, 13 containers, quiet): loki 57 MiB, alloy 70 MiB, the others within a few MiB of
  the line above; host `used` **4.0 GiB**, `available` **7.7 GiB**, swap 812 KiB. Limits total 6912 MiB of 12 GiB.
- From step 3.2 the VM no longer compiles: CI builds the images. The Maven builds were the VM's biggest
  short-lived memory user, and that is part of the headroom.
- **Alternative:** limits equal to the measured idle use plus a margin (~2.5 GB in total). That would fit even more
  on the VM, but the first load test (Day 4) would OOM-kill the services.

## 7. Nginx in front of the gateway + the client IP
- `deploy/nginx/flashsale.conf` (installed by `bootstrap.sh proxy <domain>`):
  - HTTP → HTTPS redirect, certbot's TLS settings
  - only `/api/` and exactly `/actuator/health` go to `127.0.0.1:8080`; the rest is the placeholder page, so no
    other actuator endpoint is reachable
  - `client_max_body_size 1m` (413 above)
  - `proxy_read_timeout 20s` (above the gateway's 15 s, so the gateway's 504 ProblemDetail wins)
- **Problem found in planning, proven with a failing test:** the gateway rate-limits by `getRemoteAddress()`. Behind
  Nginx that is the same Docker bridge address for every client, so one user's 5 failed logins would block login
  for everybody. `GatewayRateLimitIT.loginLimitIsPerForwardedClientAddressBehindTheProxy`: before the fix, client
  .2 got **429** after client .1 used its 5 logins; after it, **200**.
- **Fix:** `server.forward-headers-strategy: native` (Reactor Netty takes the client address from
  `X-Forwarded-For`). Nginx **overwrites** `X-Forwarded-For` with `$remote_addr` and **clears** `Forwarded` (which
  Reactor Netty reads first). Checked in an `nginx:1.24` container with a fake upstream: a client sending
  `X-Forwarded-For: 6.6.6.6` and `Forwarded: for=6.6.6.6` arrived as `xff=[<peer address>] forwarded=[]`.
- **Why trusting the header is safe here:** the gateway port is published on `127.0.0.1` only. The only other
  callers are our own containers on the Docker network.
- **Alternative:** `XForwardedRemoteAddressResolver.maxTrustedIndex(1)` in `RateLimitKeyResolver`. It's explicit
  in code and doesn't depend on the bind address, but it's more code. If the gateway is ever reachable without
  Nginx, switch to it (or to a trusted-proxy check).

## 8. Kafka topic auto-creation off
`KAFKA_AUTO_CREATE_TOPICS_ENABLE: "false"`: all 4 topics and their 4 `.DLT` topics are `NewTopic` beans (order,
payment, and each consumer's DLT config). A typo in a topic name now fails loudly instead of creating a topic with
broker defaults. A consumer that starts before the producer has created its topic logs
`UNKNOWN_TOPIC_OR_PARTITION` (seen locally for `order.failed`, where auto-create is still on and the consumer's
request created it). With auto-create off it has to wait until the producer creates the topic. On the VM the topics
already exist in the `kafkadata` volume. **Not yet verified:** a fresh volume, i.e. that every consumer group gets
its partitions once the producers have started. Check it with `kafka-consumer-groups.sh --describe --all-groups`.

## 9. Build stage: `maven:3.9.16-eclipse-temurin-21` (chosen, step 4.4) vs `eclipse-temurin:21-jdk` + `./mvnw`
**Why it changed:** with `./mvnw`, every image build first downloaded Maven 3.9.16 from Maven Central with `wget`.
On GitHub runners that download failed on 2026-11-30 (Deploy 46474498562) and three times on 2026-12-01 (Deploy
46684969577 twice, CI 46713250807 `stack` job); each time a re-run passed. From the laptop the same URL and the same
base image downloaded fine (HTTP 200), so the cause is on the runner/Maven Central side and not under our control.
Maven's own dependency downloads in the same builds never failed.

**Now:** the build stage starts `FROM maven:3.9.16-eclipse-temurin-21` and runs `mvn`. Maven is in the image, so the
`wget` step and the `unzip` install (only needed for the wrapper's zip) are gone. Checked before the change: the tag
has linux/amd64 (runners, laptop) and linux/arm64 (VM builds via `manual-deploy.sh`); `mvn -v` in it shows Maven
3.9.16 and Java 21 (Temurin 21.0.12.1). An order-service image built from it starts Spring Boot, Tomcat, Hikari
and Flyway (stopped only at the missing database, as expected without one). The runtime stage is unchanged.

**Alternative:** keep `./mvnw` and retry the download (e.g. 3 attempts) → smaller change, but every build still
depends on that download, and if the runners' requests are refused the retries fail the same way.

**Trade-off:** the Maven version lives in two places: the image tag here and `.mvn/wrapper/maven-wrapper.properties`
(laptop, CI's test job). Both files carry a "keep in step" comment. The image is pulled from Docker Hub instead,
which every build already depends on (the `eclipse-temurin` images).

## 10. Deploy images from the jars the CI test job built (chosen, 2026-12-13) vs Maven in every image build
**Why it changed:** section 9 removed the Maven *download*, but each `publish` job still ran `mvn package` inside
`docker build` with an empty `~/.m2` (the BuildKit cache mount is not kept between GitHub runners), so each one
downloaded every dependency from Maven Central. Central then answered **429 Too Many Requests** on the very first
file (`spring-boot-starter-parent` pom): Deploy 49085822960 (catalog, then order on the re-run) and 49094408780
(catalog), merges of PRs #42 and #43; re-runs passed. "Maven's own dependency downloads never failed" (section 9)
no longer held. Meanwhile the `ci / test` job of the same run had already built all 5 jars, with dependencies from
`setup-java`'s cache, and never failed.

**Now:**
- `ci.yml` test job: after `mvn verify`, outside pull requests, uploads the 5 service jars as artifact
  `service-jars` (1 day).
- `deploy.yml` publish jobs: `gh run download` of that artifact (the GitHub CLI is on the runner: no extra action
  to pin), then build with `JAR_FROM=jar-prebuilt` and the named build context `jars=./jars`.
- `deploy/Dockerfile`: `ARG JAR_FROM=jar-maven` chooses where `/app.jar` comes from: `jar-maven` (default, as before:
  laptop, CI stack job, VM `manual-deploy.sh`) or `jar-prebuilt` (`FROM scratch`, one `COPY --from=jars`). BuildKit
  builds only the stages the final image needs, so the other source costs nothing. A named context is needed because
  `.dockerignore` hides `**/target/` in the main context.
- Bonus: **the deployed jar is the tested jar**. Before, each publish job compiled the source again.

**Checked on the laptop (2026-12-13):** `actionlint` clean; order-service image built both ways. Prebuilt (context
in CI's layout `order-service/target/`, with a `.jar.original` next to the jar): no `mvn` step in the log (the
`jar-maven` stage never ran), the wildcard matched the jar only. Default: the `jar-maven` stage ran Maven as before,
`jar-prebuilt` was skipped and no `jars` context was needed. Both images: same `/app` layout, 93 libraries; the 92
third-party jars have identical checksums, only our `common-lib` jar differs (compiled separately in each build).
**Proven on GitHub (2026-12-13):** Deploy 49101534396 (merge of PR #45) and 49102860673 (PR #44): every publish job
ran "Download the tested jars", built with `JAR_FROM=jar-prebuilt` (`[jar-prebuilt] COPY --from=jars
<service>/target/<service>-*.jar` in all 10 logs), and **0 lines** with `mvn`, `Downloading from` or
`repo.maven.apache.org`; publish jobs 62-96 s; both deploys and the HTTPS smoke test green.

**Alternatives:** persist the cache mount between runners (a third-party "cache dance" action) → Dockerfile stays
simple, but a new action and still 5 Maven builds per deploy. A Maven mirror → an outside service that can fail
too. Maven's built-in retry on 429 already ran (the failures came ~31 s into the step) and wasn't enough.

**Trade-off:** two ways to build an image from one Dockerfile (one more build argument to understand), and the
publish jobs now depend on an artifact of the test job.

**The CI `stack` job too (2026-12-14, branch `ci/stack-prebuilt-jars`).** It still ran `mvn package` inside
`docker build` (`compose build --quiet`) and failed 3 times ~40 s into that step on auth-service (PRs #45, #50, #51;
re-runs passed; the cause stayed hidden behind `--quiet` + `mvn -q`). Now the job builds the 5 jars on the runner
(`setup-java` Maven cache, `./mvnw -DskipTests package`, like the test job and in parallel with it), and
`stack.sh build_images` builds each image from its jar with `JAR_FROM=jar-prebuilt` (image name and `PORT` read from
`compose config`); compose then finds the images and doesn't build. A failed build prints its full output.
Alternative: wait for the test job's artifact (`needs: test`) → no second Maven build, but the stack job would start
~7 min later on every PR. Laptop check: the `jq` lookups return the 5 image names and ports from `compose config`;
the gateway image built through `[jar-prebuilt]`; `compose --dry-run up` then starts it without a build step.
