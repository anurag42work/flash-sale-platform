# Performance

Every number here was measured, with the setup below. Rows are only added from a real run; the result JSON of each
run is in [`loadtest/results/`](../loadtest/results/). Method and choices: [decision 016](decisions/016-load-tests.md).
How to run: [runbook section 15](deploy/oracle-vm.md).

## Results

| Date | Change | Target RPS | Achieved RPS | p50 | p95 | p99 | Error % | VM CPU % | Notes |
|---|---|---:|---:|---:|---:|---:|---:|---:|---|
| | | | | | | | | | |

- **Change**: what is different from the row before (`baseline` for the first rows, then e.g. `incident 006 fix`).
- **Achieved RPS**: requests per second during the 5-minute hold (the k6 summary's "achieved (hold phase)").
- **p50 / p95 / p99, Error %**: all requests of the scenario (`all (scenario)` line); per request type in the JSON.
- **VM CPU %**: average busy CPU of the VM during the hold (`vmstat`, runbook 15), 100 % = both cores.
- **Notes**: dropped iterations, which threshold failed, what Grafana showed (CPU, Hikari pending, consumer lag, GC).

## Test setup

| | |
|---|---|
| System under test | Oracle Cloud A1 (Ampere, arm64), 2 OCPU / 12 GB RAM, Ubuntu 24.04, Docker; 11 containers with the limits in [decision 011](decisions/011-docker-images.md) section 6. Nginx + TLS in front of the gateway |
| Load generator | k6 2.3.0 on the laptop (Windows 11, 8 GB RAM, CPU: _to fill_), IntelliJ closed, `wsl --shutdown` (Docker off) |
| Network | Home connection → VM over the internet (HTTPS). Round-trip time to the VM: _to fill (TCP connect time, runbook 15)_ ms |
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
| | | | |
