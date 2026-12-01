# Performance

Every number here was measured, with the setup below. Rows are only added from a real run; the result JSON of each
run is in [`loadtest/results/`](../loadtest/results/). Method and choices: [decision 016](decisions/016-load-tests.md).
How to run: [runbook section 15](deploy/oracle-vm.md).

## Results

| Date | Change | Target RPS | Achieved RPS | p50 | p95 | p99 | Error % | VM CPU % | Notes |
|---|---|---:|---:|---:|---:|---:|---:|---:|---|
| 2026-11-30 | baseline | 50 | 50.0 | 45 ms | 75 ms | 137 ms | 0.00 | 57* | All thresholds passed, 0 dropped. Orders p95 126 ms. [JSON](../loadtest/results/2026-11-30-1908Z-baseline-50rps.json) |
| 2026-11-30 | baseline | 100 | 100.0 | 43 ms | 61 ms | 161 ms | 0.00 | – | First 100 RPS run, CPU not measured. [JSON](../loadtest/results/2026-11-30-1942Z-baseline-100rps.json) |
| 2026-11-30 | baseline (repeat) | 100 | 100.0 | 42 ms | 59 ms | 111 ms | 0.00 | 58* | All thresholds passed, 0 dropped. Orders p95 74 ms. Same as the first run within 2 ms at p95. [JSON](../loadtest/results/2026-11-30-1955Z-baseline-100rps.json) |
| 2026-11-30 | baseline | 200 | 185.2 | 1120 ms | 3302 ms | 4842 ms | 0.32 | 98 | **FAILED** (p95 of every type, order errors 3.23 %). 4990 dropped iterations: all 400 VUs waiting. Max 10.3 s. [JSON](../loadtest/results/2026-11-30-2020Z-baseline-200rps.json) |
| 2026-12-01 | 006 before (`order-list.js`, main 6711d4f) | 50 | 50.0 | 52 ms | 244 ms | 420 ms | 0.00 | 50 | Only `GET /api/orders?size=20` (22 SQL/request). First run after a redeploy: cold JVMs in the first ~1.5 min. [JSON](../loadtest/results/2026-12-01-1345Z-order-list-50rps.json), [incident 006](incidents/006-n-plus-one.md) |
| 2026-12-01 | 006 before | 100 | 100.0 | 50 ms | 147 ms | 252 ms | 0.00 | 67 | Hikari pending 0, order-service CPU ~17-19 %. [JSON](../loadtest/results/2026-12-01-1356Z-order-list-100rps.json) |
| 2026-12-01 | 006 after (fix: 3 SQL/request) | 50 | 49.9 | 50 ms | 153 ms | 443 ms | 0.00 | 47 | 17 dropped (k6 needed 67 VUs: a slow moment around the end of the hold). [JSON](../loadtest/results/2026-12-01-1636Z-order-list-50rps.json) |
| 2026-12-01 | 006 after | 100 | 100.0 | 54 ms | 332 ms | 650 ms | 0.00 | 59 | order-service CPU ~12 %; tail from short slow moments during the hold + one Hikari spike (10 active, 13 pending) near the end, cause not found. Not a clean comparison for p95/p99, see incident 006. [JSON](../loadtest/results/2026-12-01-1652Z-order-list-100rps.json) |
| 2026-12-01 | 006 after | 200 | 194.6 | 524 ms | 2694 ms | 3714 ms | 0.00 | 97 | **FAILED** (p95). 1103 dropped. order-service Hikari pending up to ~190 (pool 10), server-side p95 1.6-2.3 s, gateway GC up to ~13 %. [JSON](../loadtest/results/2026-12-01-1705Z-order-list-200rps.json) |
| 2026-12-01 | 006 after | 150 | 150.0 | 58 ms | 239 ms | 486 ms | 0.00 | 77 | All passed, 0 dropped, Hikari pending 0. [JSON](../loadtest/results/2026-12-01-1714Z-order-list-150rps.json) |
| 2026-12-01 | 006 after (repeat) | 100 | 100.0 | 50 ms | 235 ms | 493 ms | 0.00 | 61 | Third run of the series (warm JVMs). Same VM CPU as the first after-run (59), p95 between the two earlier 100 RPS runs (147, 332). [JSON](../loadtest/results/2026-12-01-1721Z-order-list-100rps.json) |
| 2026-12-01 | 007 after (index `orders(user_id, created_at)`) | 100 | 99.4 | 143 ms | 2357 ms | 8793 ms | 0.08 | – | **Doesn't count**: Docker Desktop was still running on the laptop, k6 short of RAM (16 timeouts of 60 s, 222 dropped). [JSON](../loadtest/results/2026-12-01-1904Z-order-list-100rps.json), [incident 007](incidents/007-missing-index.md) |
| 2026-12-01 | 007 after | 100 | 100.0 | 42 ms | 52 ms | 120 ms | 0.00 | 45 | Docker closed. Order list p95 inside order-service ~10-20 ms, Hikari pending 0. [JSON](../loadtest/results/2026-12-01-1912Z-order-list-100rps.json) |
| 2026-12-01 | 007 after | 150 | 150.0 | 43 ms | 62 ms | 151 ms | 0.00 | 54 | All passed, 0 dropped. [JSON](../loadtest/results/2026-12-01-1920Z-order-list-150rps.json) |
| 2026-12-01 | 007 after | 200 | 200.1 | 47 ms | 273 ms | 716 ms | 0.00 | 66 | **Passed** (failed before the index: 194.6, p95 2694 ms, CPU 97 %). 10 dropped, order-service Hikari pending 0. [JSON](../loadtest/results/2026-12-01-1928Z-order-list-200rps.json) |
| 2026-12-01 | 007 after | 300 | 299.6 | 61 ms | 1030 ms | 1662 ms | 0.00 | 89 | **FAILED** (p95). 132 dropped. Gateway p95 ~700-800 ms and GC up to ~9 %, order-service p95 ~120-180 ms, order Hikari pending spikes ~24 and ~50. [JSON](../loadtest/results/2026-12-01-1938Z-order-list-300rps.json) |

(*) Not comparable with each other: 57 % at 50 RPS and 58 % at 100 RPS can't both be right for twice the load. The idle VM
measured **21 %** (2026-12-01, `vmstat`, no load), and the 50 RPS sample probably caught part of k6's setup (200 BCrypt
registrations + logins: the auth-service spikes at the start of every run in the [CPU panel](img/baseline-jvm-hikari.png)).
Only the 98 % at 200 RPS is clear-cut. Next runs: start `vmstat` strictly after k6 shows the `baseline` progress line.

- **Change**: what is different from the row before (`baseline` for the first rows, then e.g. `incident 006 fix`).
- **Achieved RPS**: requests per second during the 5-minute hold (the k6 summary's "achieved (hold phase)").
- **p50 / p95 / p99, Error %**: all requests of the scenario (`all (scenario)` line); per request type in the JSON.
- **VM CPU %**: average busy CPU of the VM during the hold (`vmstat`, runbook 15), 100 % = both cores.
- **Notes**: dropped iterations, which threshold failed, what Grafana showed (CPU, Hikari pending, consumer lag, GC).

## Test setup

| | |
|---|---|
| System under test | Oracle Cloud A1 (Ampere, arm64), 2 OCPU / 12 GB RAM, Ubuntu 24.04, Docker; 11 containers with the limits in [decision 011](decisions/011-docker-images.md) section 6. Nginx + TLS in front of the gateway |
| Load generator | k6 2.3.0 on the laptop (Windows 11, 8 GB RAM, Intel Core i5-8265U 1.6 GHz, 4 cores), IntelliJ closed, `wsl --shutdown` (Docker off) |
| Network | Home connection → VM over the internet (HTTPS). Round-trip time to the VM: ~65 ms (TCP connect time, 4 of 5 tries; the first, 513 ms, included DNS) |
| Test | `loadtest/baseline.js`: 200 users, 80 % product list (random page), 10 % product detail, 10 % order (1 unit); ramp 1 min, hold 5 min, open model (arrival rate) |
| Data | 10 000 seeded products (`LOAD-`, 1 000 000 units each, `scripts/vm/loadtest-seed.sh`) + what earlier runs left in the DB (orders, users) |
| During the test | Login/register limits raised, other limits as in production; trace sampling 0.1 |

## Breaking point

Step the target up (50 → 100 → 200 → 400 → ...) with a pause between runs, until one of these happens:
- error % above 1 %, or p95 above 500 ms (a threshold fails),
- p95/p99 jump compared with the step before (latency grows faster than load: a queue is building up somewhere),
- achieved RPS stays below the target, or `dropped iterations` > 0.

The last step that passes is the capacity; the first one that fails shows **why**:

| Grafana shows | Likely bottleneck |
|---|---|
| VM CPU near 100 %, all services busy (dashboard 2: CPU) | CPU: the VM itself (2 cores for 11 containers) |
| Hikari pending > 0, connection wait time up (dashboard 2) | DB pool too small or slow queries (incidents 007/008) |
| Consumer lag rising, outbox_pending rising (dashboard 3) | Kafka consumers or the relay can't keep up |
| GC share up, heap near max (dashboard 2) | Memory: heap too small for the load |
| One endpoint's p95 up, others fine (dashboard 1, k6 per-type lines) | That endpoint's query or code (incident 006 N+1) |
| Laptop CPU near 100 %, `dropped iterations` > 0, VM idle | The load generator, not the system: the run doesn't count |

| Date | Breaking step (RPS) | First symptom | Evidence |
|---|---|---|---|
| 2026-11-30 | between 100 (passes) and 200 (fails) | VM CPU 98 %, and catalog-service's DB pool becomes the queue | Analysis below |
| 2026-12-01 | order list only (`order-list.js`), after fix 006: between 150 (passes) and 200 (fails) | VM CPU 97 %, order-service's DB pool becomes the queue (pending ~190) | [incident 006](incidents/006-n-plus-one.md), capacity section |
| 2026-12-01 | order list only, after fix 007 (index): between 200 (passes) and 300 (fails) | VM CPU 89 %, the gateway becomes the slowest hop (p95 ~700-800 ms, GC ~9 %), order pool spikes again | [incident 007](incidents/007-missing-index.md), "The new bottleneck at 300 RPS" |

### Analysis of the 200 RPS run (2026-11-30, local 01:44-01:50)
From the k6 result JSON and three Grafana screenshots over all four runs (Prometheus data; the service logs were gone
because the containers were recreated afterwards). The panel readings come from the screenshots.

| Where | 50 / 100 RPS | 200 RPS | Screenshot |
|---|---|---|---|
| VM CPU (`vmstat`) | ~57 % (see the note above) | **98 %** | – |
| CPU per JVM | every service low | gateway highest (~30 %), catalog and order next | [JVM + Hikari](img/baseline-jvm-hikari.png) |
| catalog-service Hikari | pending 0, connection wait max ~28 ms | **pending up to ~190 threads, wait for a connection up to ~7 s** (pool: 10) | [JVM + Hikari](img/baseline-jvm-hikari.png) |
| order-service threads | ~50 | ~220 (Tomcat's default maximum is 200 request threads) | [JVM + Hikari](img/baseline-jvm-hikari.png) |
| gateway GC | ~0 % | **~20 % of the time in GC pauses** | [JVM + Hikari](img/baseline-jvm-hikari.png) |
| Errors | none | `POST /api/orders` 503 from order-service and the gateway (3.23 % of orders), 5xx rate of order-service up to ~12 % for a moment; alerts `HighLatencyP95` firing for gateway and order | [Service overview](img/baseline-overview.png) |
| Kafka / outbox | lag 0, outbox pending < 10 | lag max 5, outbox pending max ~20: **kept up**; catalog's `order.failed` listener up to ~3 s per record (waits for the same DB pool) | [Kafka + outbox](img/baseline-kafka-outbox.png) |

**Reading:** at 200 RPS the 2 cores are full, every request gets slower, and catalog-service's 10 database connections
are held longer. Its request threads then queue for a connection (up to ~190 waiting, up to ~7 s each). The order
service calls catalog with a 2 s read timeout, so slow reserves turn into 503 for the client (the 3.23 % order errors),
and order-service's threads pile up waiting for catalog. Kafka and the outbox were not the bottleneck.

**Candidates for step 4.4** (each to be proven and re-measured with this test, not assumed): catalog's pool and its
queries (incident 008 pool exhaustion, 007 missing index), the product list (006 N+1, 009 cache: 80 % of the requests
are list reads that all hit the database), the gateway's GC under load (heap 70 % of 512 MiB), and the VM's idle
CPU of 21 % (e.g. Kafka's health check starts a JVM every 15 s).
