# Performance

Every number here was measured, with the setup below. Rows are only added from a real run; the result JSON of each
run is in [`loadtest/results/`](../loadtest/results/). Method and choices: [decision 016](decisions/016-load-tests.md).
How to run: [runbook section 15](deploy/oracle-vm.md) (rate tests), section 16 (flash sale and volume, step 5.1).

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
| 2026-12-02 | 008 after (`6eb4c79`: 2 s pool wait, 503 `SERVICE_BUSY`) | 300 | – | – | – | – | – | – | **Doesn't count**: k6 setup failed (register 429, the gateway still had the production limits). [JSON](../loadtest/results/2026-12-02-1525Z-order-list-300rps.json), [incident 008](incidents/008-pool-exhaustion.md) |
| 2026-12-02 | 008 after | 300 | 272.8 | 880 ms | 2514 ms | 3664 ms | 0.06 | 96 | **FAILED** (p95). 6021 dropped. Order pool pending 75, 29 timeouts, wait max 2.05 s, held avg 23 ms. Slower than 12-01 (1030 ms): the 12-03 A/B check found the VM, not the code. [JSON](../loadtest/results/2026-12-02-1540Z-order-list-300rps.json) |
| 2026-12-02 | 008 after (`baseline.js`) | 200 | 191.3 | 603 ms | 2977 ms | 3859 ms | 6.71 | – | **FAILED**. 2685 dropped, CPU not measured. Catalog pending 191, 4138 timeouts, **wait max 2.69 s (before: 7.21 s)**. All errors 503: gateway 503 × 4431, 0 × 500. [JSON](../loadtest/results/2026-12-02-1551Z-baseline-200rps.json) |
| 2026-12-02 | 008 after (`baseline.js`, repeat) | 200 | 199.6 | 63 ms | 718 ms | 1597 ms | 0.46 | 92 | **FAILED**. 147 dropped. Catalog pending 190, 310 timeouts, wait max 2.31 s, held avg 23 ms (run 1: 44 ms, same load, reason not found). [JSON](../loadtest/results/2026-12-02-1602Z-baseline-200rps.json) |
| 2026-12-02 | 008 after | 200 | 200.1 | 45 ms | 76 ms | 124 ms | 0.00 | 76 | Passed, 0 dropped. Order pool pending 0, held avg 4.6 ms. [JSON](../loadtest/results/2026-12-02-1619Z-order-list-200rps.json) |
| 2026-12-02 | 008 after (warm repeat) | 300 | 274.3 | 942 ms | 2437 ms | 3777 ms | 0.17 | 97 | **FAILED**. 5072 dropped. Pending 86, 105 timeouts (= the 503s), wait max 2.09 s, held avg 25 ms. [JSON](../loadtest/results/2026-12-02-1626Z-order-list-300rps.json) |
| 2026-12-03 | A/B: rollback to `a3a55fb` (before 008) | 200 | 200.3 | 45 ms | 262 ms | 598 ms | 0.00 | – | Warm-up on cold containers, CPU not read: not compared. Latencies are all requests (setup included). [JSON](../loadtest/results/2026-12-03-0806Z-order-list-200rps.json) |
| 2026-12-03 | A/B: `a3a55fb` | 200 | 200.1 | 43 ms | 68 ms | 244 ms | 0.00 | 68 | Passed, 0 dropped. Pending 0, held avg 2.8 ms. [JSON](../loadtest/results/2026-12-03-0814Z-order-list-200rps.json) |
| 2026-12-03 | A/B: `a3a55fb` | 300 | 301.2 | 103 ms | 1276 ms | 2119 ms | 0.00 | 91 | **FAILED** (p95). 372 dropped. Pending 46, wait max 2.83 s, 0 timeouts (30 s limit), held avg 14.8 ms. [JSON](../loadtest/results/2026-12-03-0823Z-order-list-300rps.json) |
| 2026-12-03 | A/B: `6eb4c79`, leak detection off | 200 | 200.3 | 45 ms | 197 ms | 1441 ms | 0.00 | 74 | First run after the containers were recreated (cold). 142 dropped. [JSON](../loadtest/results/2026-12-03-0848Z-order-list-200rps.json) |
| 2026-12-03 | A/B: `6eb4c79`, leak detection off | 300 | 296.0 | 75 ms | 1372 ms | 2224 ms | 0.00 | 92 | **FAILED** (p95). 737 dropped. Pending 31, wait max 1.10 s, 0 timeouts, held avg 13.7 ms. [JSON](../loadtest/results/2026-12-03-0856Z-order-list-300rps.json) |
| 2026-12-03 | A/B: `6eb4c79` as deployed | 200 | 200.1 | 44 ms | 69 ms | 148 ms | 0.00 | 69 | Passed, 0 dropped. Same as `a3a55fb` (68 ms, 68 %): the fix costs nothing measurable here. [JSON](../loadtest/results/2026-12-03-0910Z-order-list-200rps.json) |
| 2026-12-03 | A/B: `6eb4c79` as deployed | 300 | 294.1 | 176 ms | 1582 ms | 2570 ms | 0.14 | 94 | **FAILED** (p95). 1082 dropped. Pending 78, 89 timeouts (≈ the errors: 503 `SERVICE_BUSY`), wait max 2.13 s, held avg 17.5 ms. [JSON](../loadtest/results/2026-12-03-0918Z-order-list-300rps.json) |
| 2026-12-03 | 009 before (`00a4ac6`, no cache) | 200 | 160.1 | 2075 ms | 4342 ms | 5801 ms | 0.77 | 99 | **FAILED**. 13 837 dropped. Catalog pending 189, 396 timeouts, wait max 2.09 s, held avg 50 ms, 145 borrows/s. [JSON](../loadtest/results/2026-12-03-1010Z-baseline-200rps.json), [incident 009](incidents/009-product-cache.md) |
| 2026-12-03 | 009 before (repeat) | 200 | 198.7 | 87 ms | 1420 ms | 2495 ms | 1.24 | 94 | **FAILED**. 404 dropped. [JSON](../loadtest/results/2026-12-03-1022Z-baseline-200rps.json) |
| 2026-12-03 | 009 after (`493ff60`, product cache) | 200 | 181.5 | 638 ms | 3733 ms | 4998 ms | 0.00 | 95 | **FAILED** (p95). 7112 dropped. First load on JVMs started at 12:37Z (warm-up): catalog pending 1, 0 timeouts, held avg 15 ms; every service slower and using more CPU than in the next run. List cache hits 93.5 %. [JSON](../loadtest/results/2026-12-03-1446Z-baseline-200rps.json) |
| 2026-12-03 | 009 after (repeat) | 200 | 200.1 | 47 ms | 112 ms | 208 ms | 0.00 | 81 | **Passed**, 0 dropped: first passing 200 RPS baseline. Catalog 1 of 10 active, pending 0, held avg 3.5 ms, 61 borrows/s. List hits 94.4 %, product 68.5 %. [JSON](../loadtest/results/2026-12-03-1506Z-baseline-200rps.json) |
| 2026-12-03 | 009 after (repeat) | 200 | 200.0 | 46 ms | 116 ms | 244 ms | 0.00 | 82 | **Passed**, 0 dropped. Same as the run before. Redis during hold: 1461 keys, 3.04 MB, 0 evicted. [JSON](../loadtest/results/2026-12-03-1521Z-baseline-200rps.json) |
| 2026-12-03 | 009 after, next step up (warm) | 300 | 287.3 | 649 ms | 1866 ms | 3234 ms | 0.00 | 97 | **FAILED** (p95 of every type). 3826 dropped: all 400 VUs waiting. No errors: requests queue, nothing times out. [JSON](../loadtest/results/2026-12-03-1532Z-baseline-300rps.json) |
| 2026-12-20 | 019 after (`d9742b0`), warm-up after the deploy | 100 | 100.0 | 113 ms | 286 ms | 549 ms | 0.00 | – | Not compared. 0 dropped. [JSON](../loadtest/results/2026-12-20-0630Z-baseline-100rps.json) |
| 2026-12-20 | 019 after | 100 | 100.0 | 48 ms | 66 ms | 105 ms | 0.00 | ~53 (**) | **Passed**, 0 dropped. Fastest list request 41 ms (2026-12-13: 20 ms): probably a longer network path that day. [JSON](../loadtest/results/2026-12-20-0646Z-baseline-100rps.json) |
| 2026-12-20 | same code (`a5901cc`, docs only), warm-up between the cold and the warm flash sale | 100 | 99.9 | 151 ms | 500 ms | 958 ms | 0.00 | – | Not compared. 41 dropped, list p95 525 ms over the threshold. [JSON](../loadtest/results/2026-12-20-0811Z-baseline-100rps.json) |

(**) `vmstat` repeats its 2 header lines about every 20 rows, and the runbook's command counted them as 100 % busy: it
printed 56 % over 64 samples for 60 real ones, which is (56 × 64 − 4 × 100) / 60 ≈ 53 %. The earlier CPU values in this
table were probably measured with the same command and are then also a little too high (up to ~3 points at 50 %, ~1 at
80 %). Fixed in runbook 15 (`vmstat -n`).

(*) Not comparable with each other: 57 % at 50 RPS and 58 % at 100 RPS can't both be right for twice the load. The idle VM
measured **21 %** (2026-12-01, `vmstat`, no load), and the 50 RPS sample probably caught part of k6's setup (200 BCrypt
registrations + logins: the auth-service spikes at the start of every run in the [CPU panel](img/baseline-jvm-hikari.png)).
Only the 98 % at 200 RPS is clear-cut. Next runs: start `vmstat` strictly after k6 shows the `baseline` progress line.

**Runs at saturation are noisy.** The same code (`6eb4c79`, order list 300 RPS) gave p95 2437-2514 ms at 96-97 % CPU
on 2026-12-02 and 1582 ms at 94 % on 2026-12-03. To compare two versions of the code, run both on the same day,
one after the other (incident 008 "A/B check"), and don't compare single runs from different days at the limit.

- **Change**: what is different from the row before (`baseline` for the first rows, then e.g. `incident 006 fix`).
- **Achieved RPS**: requests per second during the 5-minute hold (the k6 summary's "achieved (hold phase)").
- **p50 / p95 / p99, Error %**: all requests of the scenario (`all (scenario)` line); per request type in the JSON.
- **VM CPU %**: average busy CPU of the VM during the hold (`vmstat`, runbook 15), 100 % = both cores.
- **Notes**: dropped iterations, which threshold failed, what Grafana showed (CPU, Hikari pending, consumer lag, GC).

## Flash sale and volume (step 5.1)

Design: [decision 021](decisions/021-flash-sale-volume-tests.md). Rows are added only from real runs.

**Flash sale** (`loadtest/flash-sale.js`): USERS shoppers, one product, one order each at the same start time, every
10th resends the same request. Invariants (`scripts/vm/verify-invariants.sh`) ≥ 1 min after the run.

| Date | Users | Stock | Accepted (202) | Out of stock (409) | Unexpected | Retries replayed / mismatched | Send spread p95 | Order p95 | Invariants | Laptop k6 memory | Notes |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 2026-12-04 | 20 | 10 | 10 | 10 | 0 | 1 / 0 (+1 after 409) | 11 ms | – | PASS | – | Dry run (`95ff7ec`), all thresholds passed. After: 9 confirmed, 1 FAILED (mock decline) with its unit released: available 1 + held 9 = 10. Lag 0, DLT 0 before and after. Order p95 not recorded (script bug, fixed: per-name thresholds). [JSON](../loadtest/results/2026-12-04-1534Z-flash-sale-20users.json) |
| 2026-12-04 | 20 | – | – | – | – | – | – | – | – | – | **Doesn't count**: setup stopped (product 380008 has 100 units, run started with the default `STOCK=10`), 0 orders sent, yet "thresholds all passed". Script fixed: a run must send USERS orders. [JSON](../loadtest/results/2026-12-04-1542Z-flash-sale-20users.json) |
| 2026-12-04 | 200 | 100 | 72 | 5 | **123** (503) | 7 / 0 | 7 ms | 5723 ms | **FAIL**: available + held = 72, expected 100 | – | **FAILED** (`flash_unexpected`). **28 units lost**: catalog committed 102 reservations, 74 orders exist; the 503s are order-service's 2 s read timeout to catalog while catalog was still reserving. [Incident 015](incidents/015-reservation-timeout-leak.md). Order p50 4242 ms. No overselling, no duplicate buyer, lag 0, DLT 0. 2 more orders came from retries after a 503 (correct). [JSON](../loadtest/results/2026-12-04-1545Z-flash-sale-200users.json) |
| 2026-12-19 | 200 | 100 | 70 | 21 | **107** | 7 / 0 (+1 after 409) | 8 ms | 10759 ms | **FAIL**: 76, expected 100; 4 idempotency keys IN_PROGRESS | – | **FAILED** (`flash_unexpected`, 2 sign-ups failed). Before the 015 fix (`d43c3ef`): **24 units lost**. Order p50 9222 ms. [JSON](../loadtest/results/2026-12-19-0400Z-flash-sale-200users.json) |
| 2026-12-19 | 20 | 10 | 10 | 10 | 0 | 2 / 0 | 0 ms | 2174 ms | not in the output sent | – | Warm-up after the 015 deploy (`8744fdf`), all thresholds passed. Order p50 2128 ms. [JSON](../loadtest/results/2026-12-19-1548Z-flash-sale-20users.json) |
| 2026-12-19 | 200 | 100 | 85 | 48 | **67** | 7 / 0 (+8 after 409) | 7 ms | 5883 ms | Stock **PASS: 100**; the only FAIL is 4 idempotency keys IN_PROGRESS, left from before this run | – | **After the 015 fix** (`8744fdf`): **0 units lost**. Still FAILED in k6 (`flash_unexpected`): catalog is still slow under the burst (C2b). 95 orders: 90 confirmed, 5 FAILED with their units released; 10 available at the end. 4 orders came from retries after an error. Order p50 4286 ms. Lag 0, DLT 0. [Incident 015](incidents/015-reservation-timeout-leak.md). [JSON](../loadtest/results/2026-12-19-1552Z-flash-sale-200users.json) |
| 2026-12-20 | 200 | 100 | 100 | 100 | **0** | 11 / 0 (+9 after 409) | 4 ms | 2721 ms | **All PASS** | ~100 for ~2 s | **First passing 200-user run** (`d9742b0`), on JVMs warm from ~25 min of 100 RPS runs and a drill. Order p50 1910 ms. 101 orders (1 from a retry after 409): 89 confirmed, 12 FAILED with their units released. Longest wait for a catalog DB connection 114 ms, longest held 127 ms, 0 pool timeouts: the hot row is not the main cost in this run. Whether the warm JVMs made the difference: tested in the next two rows. [JSON](../loadtest/results/2026-12-20-0718Z-flash-sale-200users.json) |
| 2026-12-20 | 200 | 100 | 68 | 0 | **132** | 5 / 0 | 6 ms | 9733 ms | **All PASS** | – | **COLD: FAILED** (`flash_unexpected`). Same service code (`a5901cc`, only docs changed), first load after the deploy. Order p50 8611 ms. 83 orders (15 from retries after an error): 76 confirmed, 7 FAILED with their units released; 21 available, 3 awaiting expiry. [JSON](../loadtest/results/2026-12-20-0802Z-flash-sale-200users.json) |
| 2026-12-20 | 200 | 100 | 100 | 100 | **0** | 12 / 0 (+8 after 409) | 6 ms | 2596 ms | **All PASS** | – | **WARM: passed.** Same containers, after 6 min of the 100 RPS mix. Order p50 2201 ms. 100 orders: 81 confirmed, 19 FAILED with their units released. [JSON](../loadtest/results/2026-12-20-0833Z-flash-sale-200users.json) |
| 2026-12-20 | 200 | 100 | 95 | 68 | **37** | 10 / 0 (+5 after 409) | 7 ms | 4686 ms | **All PASS** | – | **Restarted services + `warm-up.sh`, 10 rounds (4000 requests): FAILED** (`flash_unexpected`), but better than cold. Order p50 3814 ms. 0 catalog pool timeouts, so not the failure of the cold run. 2 orders came from retries after an error. 100 orders: 90 confirmed, 10 FAILED with their units released. [JSON](../loadtest/results/2026-12-20-0905Z-flash-sale-200users.json) |
| 2026-12-20 | 200 | 100 | 100 | 100 | **0** | 6 / 0 (+14 after 409) | 7 ms | 2655 ms | **All PASS** | – | **Restarted services + `warm-up.sh`, 40 rounds (16 000 requests, 218 s): passed.** Order p50 2057 ms, the same as on warm services. 0 catalog pool timeouts. 102 orders (2 from retries after 409): 94 confirmed, 8 FAILED with their units released. [JSON](../loadtest/results/2026-12-20-0918Z-flash-sale-200users.json) |
| 2026-12-20 | 200 | 100 | 96 | 20 | **84** | 10 / 0 (+4 after 409) | 9 ms | 10016 ms | **All PASS** | – | **COLD again: FAILED** (`flash_unexpected`). ~5 min after the deploy of `e521ec3`, meant to prove the warm-up in `deploy.sh`, but that deploy still ran the old `deploy.sh` without it (decision 012, 7b). Order p50 8747 ms. 1 order came from a retry after an error. 100 orders: 89 confirmed, 11 FAILED with their units released. [JSON](../loadtest/results/2026-12-20-1002Z-flash-sale-200users.json) |
| 2026-12-20 | 200 | 100 | 100 | 100 | **0** | 6 / 0 (+14 after 409) | 4 ms | 3088 ms | **All PASS** | – | **After a real deploy with the warm-up (`74369ae`, 40 rounds in 218 s): passed.** The sale ran 2 h 40 min after the deploy, with no other load test in between. Order p50 2457 ms. 100 orders: 92 confirmed, 8 FAILED with their units released. [JSON](../loadtest/results/2026-12-20-1325Z-flash-sale-200users.json) |

**Cold or warm services decide the flash sale (C2b, 2026-12-20).** Three runs on the same service code, in the order
warm, cold, warm: 0 / 132 / 0 unexpected answers. catalog-service's connection pool (10 connections, 2 s limit) in the
last two runs, from `pool-evidence.sh`:

| catalog-service | Cold | Warm |
|---|---|---|
| Connection held, average / max | 129 / 883 ms | 33 / 247 ms |
| Wait for a connection, average / max | 905 / 2089 ms | 11 / 163 ms |
| Pool timeouts (Prometheus estimate) | ~107 | 0 |

Each transaction holds its connection about 4 times longer when cold, so the 10 connections can't serve the burst within
the 2 s limit. "Cold" means everything that is slow after a restart (JIT, class loading, first use of caches and
connections); these runs don't separate those parts. A second cold run the same day (10:02Z) failed the same way: 84
unexpected answers, p95 10016 ms. The failing run of 2026-12-19 15:52Z also came
soon after a deploy, but nobody measured its warm counterpart.

**Warm-up script (`scripts/vm/warm-up.sh`), each time after a restart of the 5 services:** none / 10 / 40 rounds gave
132 / 37 / 0 unexpected answers (one run each; "none" was after a deploy). Latency of the sold-out orders (p50 / p95, 10 at
once) fell from 244 / 442 ms in round 1 to 69 / 104 ms in round 30; after that p50 stayed between 68 and 89 ms. With 10
rounds the errors were failed calls from order-service to catalog (24 I/O errors without a message, 9 whose message
starts with "HTTP") and 4 answers 500.

**Volume** (`loadtest/volume.js`): the baseline mix at a constant rate for 10 minutes.

| Date | Target RPS | Duration | Requests | Failed | Achieved RPS | p50 | p95 | p99 | VM CPU % | Invariants | Notes |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 2026-12-04 | 200 | 10 min | 106 644 | 3572 (3.35 %) | 177.7 | 57 ms | 3914 ms | 5385 ms | 89 | – | **Warm-up, not compared** (FAILED, 13 356 dropped, all 400 VUs busy). Same containers as the flash-sale runs, but those never used the product list/detail path or the product cache: 90 % of this traffic started cold. Orders 10.34 % errors, order p95 2264 ms (≈ the 2 s catalog timeout of incident 015; whether reservations leaked on `LOAD-` products here was not checked). [JSON](../loadtest/results/2026-12-04-1607Z-volume-200rps.json) |
| 2026-12-04 | 200 | 10 min | **120 001** | **0 (0.00 %)** | 200.0 | 42 ms | 67 ms | 160 ms | 74 | SQL: outbox + idempotency PASS (flash product still FAIL from incident 015); Kafka lag/DLT part not in the output sent | **Passed**, 0 dropped, 200 VUs. Orders p95 165 ms, list p95 58 ms, detail p95 58 ms. [JSON](../loadtest/results/2026-12-04-1632Z-volume-200rps.json) |

- **Invariants**: PASS = all SQL checks (7, since the incident 015 fix 8), consumer lag 0 and the DLT counts unchanged; otherwise the failing check.
- **Send spread p95**: k6's `flash_send_offset`, how long after the common start time 95 % of the orders had been
  sent: shows how close to "at the same moment" the burst really was.

## Test setup

| | |
|---|---|
| System under test | Oracle Cloud A1 (Ampere, arm64), 2 OCPU / 12 GB RAM, Ubuntu 24.04, Docker; 11 containers with the limits in [decision 011](decisions/011-docker-images.md) section 6. Nginx + TLS in front of the gateway |
| Nginx (step 5.1) | `worker_processes auto` (2 workers on 2 cores), `worker_connections 768` (Ubuntu default) = 1536 connections; a proxied request uses 2 (client + upstream) |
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
| 2026-12-03 | order list only, after fix 008, same-day A/B with the code before it: between 200 (passes, 68-69 % CPU for both) and 300 (fails for every version) | VM CPU 91-94 %; connections are held 5× longer than at 200 RPS, so the order pool becomes the queue. **The VM's CPU is the limit**, not the code | [incident 008](incidents/008-pool-exhaustion.md), "A/B check" |
| 2026-12-03 | full mix (`baseline.js`), after fix 009 (product cache): between 200 (passes, 81-82 % CPU) and 300 (fails). Was between 100 and 200 on 2026-11-30 | VM CPU 97 %, every request type slower by the same amount, 0 errors: the CPU is the limit | [incident 009](incidents/009-product-cache.md) |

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
