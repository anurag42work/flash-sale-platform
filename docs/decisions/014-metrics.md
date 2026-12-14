# Decision 014: metrics, dashboards and alerts (Prometheus + Grafana)

**Status:** accepted (step 4.1, 2026-11-30) · **Scope:** Micrometer in the 5 services, `deploy/compose.obs.yml`,
`deploy/prometheus/`, `deploy/grafana/`, Nginx `/grafana/`, `scripts/vm/lib.sh` (`compose_with`), CI `obs-check`

## Problem
Up to Day 3 the only signal from the live system was "healthy or not". Day 4 needs to *see* the system under load:
request rate, errors and latency per endpoint, JVM and DB pool, Kafka lag and the outbox, the circuit breaker, and the
business flow (orders placed/failed, stock). It needs that before load tests start, so the baseline and the four
bottleneck fixes (incidents 006-009) can be measured instead of guessed. All of it has to fit on the 12 GB VM.

## What we built
1. **Metrics in the services** (Micrometer → `/actuator/prometheus`): standard JVM, HTTP (with histogram buckets),
   Hikari, Kafka client and Resilience4j metrics, plus 5 of our own:

   | Metric | Where | Counted when |
   |---|---|---|
   | `orders_placed_total` | order `OrderService` | after the order + outbox transaction committed |
   | `orders_failed_total{reason}` | order `OrderSagaService` | after the commit, only on a real PENDING → FAILED; reason from a fixed list, else `OTHER` |
   | `idempotency_replays_total` | order `IdempotencyService` | a stored response is replayed (not 409/422) |
   | `stock_reserve_total{result}` | catalog `InventoryController` | around the `@Transactional` call: `reserved`, `out_of_stock`, `unknown_product` |
   | `outbox_pending` | order + payment `OutboxMetrics` | gauge: `count(*)` of unsent rows at every scrape (NaN if the DB is down) |
2. **Prometheus** (`compose.obs.yml`): scrapes the 5 services every 15 s, one job per service, keeps 7 days / max 1 GB,
   loopback only. 5 alert rules (`rules/alerts.yml`) with unit tests (`tests/alerts-test.yml`).
3. **Grafana** (`compose.obs.yml`): datasource + 5 dashboards provisioned from JSON in git, behind Nginx at
   `/grafana/` (basic auth, then Grafana's login).
4. **Deploy**: `compose_with` in `lib.sh` adds `compose.obs.yml` when the checked-out commit has it; deploy,
   manual-deploy and the CI stack use it. Health wait 300 → 600 s.
5. **CI**: job `observability (promtool)` (config + rule tests), step `obs-check` in the `stack` job (real metric and
   label names, alerts, Grafana, every dashboard query).

| Alert | Expression (short) | for |
|---|---|---|
| HighErrorRate | 5xx / all requests per service > 2 % (without `/actuator/**`) | 5m |
| HighLatencyP95 | `histogram_quantile(0.95, ...)` per service > 0.5 s | 5m |
| KafkaConsumerLagHigh | `max by (job) (records_lag_max)` > 1000 | 5m |
| CircuitBreakerOpen | `avg_over_time(resilience4j_circuitbreaker_state{state="open"}[2m]) > 0.5` (was `== 1` for 1m: never fired, [incident 018](../incidents/018-breaker-alert-flapping.md)) | 30s |
| ServiceDown (not in the plan, added) | `up == 0` | 1m |

## Choices
| Choice | Why | Alternative → trade-off |
|---|---|---|
| `/actuator/prometheus` on the app port | Service ports aren't published, Nginx forwards only `/api/` and `/actuator/health`; nothing else changes | `management.server.port` → can never leak via a route, but health checks, Dockerfile HEALTHCHECK, Nginx and CI all move |
| Count after the commit | The numbers match the database (a rolled-back order is not "placed") | Count inside the transaction → simpler, counts rollbacks |
| Fixed list of tag values (`OTHER` otherwise) | Every distinct label value is a new series in Prometheus memory | Raw reason as label → exact, but unbounded |
| `outbox_pending` computed at scrape | No thread, never stale, cheap (partial index) | 10 s timer + AtomicLong (planned) → protects the DB from very frequent scrapes, which we don't have |
| `orders_placed_total`, not `orders_created_total` | The Prometheus client drops the OpenMetrics suffix `_created`: `orders.created` was exported as `orders_total` | Keep the plan's name → a misleading metric |
| Histogram buckets 5 ms - 20 s | p95/p99 across instances with `histogram_quantile`; the bounds keep the bucket count small | Client-side percentiles → can't be combined across instances |
| Prometheus pull, one job per service | `job` = service name everywhere; a dead service is `up == 0` | Push (Pushgateway / OTLP) → one more component, silence instead of a clear "down" |
| Retention 7 d / 1 GB | Bounded disk + memory on a free VM; a week covers the load-test days | Default 15 d unbounded → more history, can fill the disk |
| No Alertmanager | Alerts show in Prometheus `/alerts` and on the overview dashboard; nothing more to run | Alertmanager → e-mail/chat notifications, one more container and a secret |
| Rule unit tests + mutation | A rule with a wrong label never fires and looks green; 2 deliberate breaks were caught | Syntax check only → proves nothing about behaviour |
| Dashboards provisioned from git | Reproducible on a new VM, reviewable in PRs | Click in the UI → faster to tweak, lost with the volume |
| Basic auth in Nginx + Grafana login | Grafana's login page is not exposed to the internet | Grafana login only → one password, Grafana's attack surface public |
| Clear `Authorization` towards Grafana | Without it Grafana tries the Nginx password as a Grafana login on every request without a session (logged `password-auth.failed`, counts toward its lockout) | Forward it → works, noisy failed logins |
| Grafana 384m (plan: 256m) | Measured 182-186 MiB with an almost empty Prometheus | 256m → OOM risk once dashboards query 7 days of real data |
| Separate `compose.obs.yml`, chosen per commit | The app runs without observability; rollback to a pre-4.1 commit still works | Everything in `compose.yml` → one file, but rollbacks and CI can't leave it out |
| Prometheus via SSH tunnel only | No new public surface | Behind Nginx too → convenient, one more thing to protect |
| CI `obs-check` | Only the real services show the real metric names; a renamed label fails the PR | Trust the defaults → a broken panel or alert goes unnoticed until needed |
| **Reload Prometheus on every deploy** (added 2026-12-13): `deploy.sh` / `manual-deploy.sh` send SIGHUP after "all healthy", then wait (≤ 30 s) on Prometheus's own `/metrics` for a successful reload newer than the signal, and print the rule count; a failed reload fails the deploy | Prometheus reads the bind-mounted `deploy/prometheus/` only at start and compose doesn't recreate it for file changes: incident 018's rule wasn't live until a manual SIGHUP (it had run 13 days). SIGHUP = no restart, no gap in the data; Prometheus keeps the old rules if the new ones don't load, so the deploy must say so | `--web.enable-lifecycle` + `POST /-/reload` → same reload, but one more admin endpoint and changed start flags. Recreate Prometheus each deploy → simplest, but a gap in the data and a WAL replay every time. Recreate only when the folder's hash changed → precise, more moving parts |

## Measured
Laptop: Windows 11, Docker Desktop/WSL2 capped at 3 GB, 2026-11-30.
- Prometheus: 30 MiB just after start, 76 MiB with Grafana querying it (no services running).
- Grafana 13.3.2 (`cpus: 0.5`): 182 MiB after start, 186 MiB peak with 3 rounds of all 47 dashboard queries over 7 days.
- Grafana first start (fresh volume, ~1700 DB migrations): 4 min 46 s once (images were being pulled at the same time)
  and 70 s once; restart 58 s. Hence the health check `start_period: 10m` and the 600 s deploy wait.
- VM (Oracle A1, 2 OCPU / 12 GB, 2026-11-30, idle shortly after the first deploy): Prometheus 37 MiB, Grafana
  225 MiB (59 % of 384 MiB); host `used` 2.9 GiB → 3.1 GiB with the 2 new containers, `available` 8.5 GiB. Details
  in decision 011 section 6.
- VM check after the deploy: all 6 targets up and all 5 alert rules inactive (Prometheus UI through an SSH tunnel), 5 dashboards in the folder "Flash sale". `kafka_producer_record_send_total`
  was empty until the first order (the Kafka producer is created lazily on the first send). After `e2e-flow.sh`: one
  series each for order-service and payment-service. That also explains the CI `obs-check` "no data" for the producer
  panel: the series were younger than the panel's 1 min `rate()` window.

## Consequences
- `GRAFANA_ADMIN_PASSWORD` must be in `/opt/flashsale/.env` **before** this is merged, or the deploy stops at
  `compose config` (nothing is restarted). New VMs get it from `manual-deploy.sh`.
- The Grafana basic-auth user is created once on the VM (`bootstrap.sh grafana`), then `bootstrap.sh proxy`
  installs the new Nginx site (runbook section 13).
- The CI `stack` job keeps its name `stack (8 containers + e2e)`: branch protection requires it by name.
- **The first deploy of this step started only 8 containers** (seen 2026-11-30): `deploy.sh` reads itself into memory
  before `git checkout`, so the deploy of the merge commit ran the *previous* `deploy.sh`, which knew only
  `compose.yml`. One manual `bash /opt/flashsale/src/scripts/vm/deploy.sh <sha>` started Prometheus and Grafana. Same
  for any future change to `deploy.sh` or `lib.sh`: it takes effect from the next deploy.
  - **Alternative:** let `deploy.sh` re-run itself (`exec`) after the checkout when it changed. Every deploy would
    then use its own commit's script, but it adds a re-entry path to a script that runs as a forced SSH command.
    Changes to these two files are rare, so a runbook note is enough.
- **Same for the Prometheus reload (2026-12-13):** it lives in `lib.sh`, so the deploy of the merge commit that
  added it still ran without it; it works from the next deploy (or one manual `deploy.sh <sha>`). **Proven on the
  VM (2026-12-14, manual `deploy.sh 447dbb6...`):** `reloaded after 2 s: 5 rules loaded` (= the 5 rules in
  `alerts.yml`); Prometheus still "Up 2 weeks" afterwards, so reloaded, not restarted. The automatic deploy of the
  merge (Deploy 49135922188) had no reload step, as expected.
- Laptop check of the reload (2026-12-13, throwaway `prom/prometheus:v3.16.0` with a test rule folder): SIGHUP after
  adding a rule → `prometheus_config_last_reload_successful 1`, newer timestamp, rules 1 → 2, no restart; SIGHUP
  after breaking the rule file → `successful 0`, timestamp unchanged, the previous 2 rules kept (log: "previous rule
  set restored"). `awk` compares the timestamp (`1.797…e+09`) with a Unix second correctly. Then the real
  `reload_prometheus` from `lib.sh` against a one-service compose project: rule added → "reloaded after 2 s: 2 rules
  loaded", exit 0; rule broken → Prometheus's parse error + "did not load the new config", exit 1; fixed again right
  after that failure → "3 rules loaded" (an earlier failure isn't mistaken for this one); no Prometheus → skipped.
