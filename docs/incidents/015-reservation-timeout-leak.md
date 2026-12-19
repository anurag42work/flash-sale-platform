# Incident 015: stock lost when the catalog call times out

| | |
|---|---|
| Status | **Reproduced on the VM (2026-12-04) and in a test (2026-12-18), fix in progress** (continuation step C2a, branch `incident/015-reservation-ids`). Failing test: `OrderFlowIT.reserveCommittedAfterTheReadTimeoutIsReleased` |
| Service | order-service (`OrderService.create`, `CatalogClient`), catalog-service (`POST /internal/...reserve`) |
| Found by | `loadtest/flash-sale.js` (step 5.1), checked by `scripts/vm/verify-invariants.sh` |
| Branch | found on `test/flash-sale-order-latency` (recorded only; no code change) |
| Decision | none yet (C2 writes the reservation decision) |

## Symptom
Flash-sale run on the VM, 2026-12-04 15:45Z (`95ff7ec`): 200 shoppers buy one product with 100 units at the same
moment.
- k6: 72 accepted (202), 5 out of stock (409), **123 × 503** "Catalog service is unavailable"; order p50 4242 ms,
  p95 5723 ms ([JSON](../../loadtest/results/2026-12-04-1545Z-flash-sale-200users.json)).
- Invariant check ≥ 1 minute later: `available + units held by orders = start stock` **FAIL: 72, expected 100**.
  Available 10, held by orders 62 (62 CONFIRMED + 12 FAILED whose units were released). **28 units are gone**: not
  for sale, not held by any order. Every other check passed (no negative stock, no duplicate buyer, no stuck
  idempotency key, outbox empty, Kafka lag 0, DLT 0). Still FAIL after the volume runs, ~1 hour later: nothing gives
  the units back.
- The effect is **undersell**, not oversell: the product looked sold out (5 shoppers got 409) while stock existed.

## How it was reproduced
1. `bash scripts/vm/flash-sale-seed.sh` (product 380008, 100 units), `verify-invariants.sh` before: all PASS.
2. Laptop: `k6 run -e BASE_URL=https://<domain> -e PRODUCT_ID=380008 -e USERS=200 loadtest/flash-sale.js`.
3. `STOCK=100 bash scripts/vm/verify-invariants.sh` one minute later.

The 20-shopper dry run before it (10 units, 15:34Z) passed every check: the leak needs enough concurrency for the
catalog call to take longer than order-service's timeout.

**In a test (2026-12-18):** `OrderFlowIT.reserveCommittedAfterTheReadTimeoutIsReleased`. The fake catalog answers a
reserve after 1.5 s (read timeout in the test: 500 ms) but still applies it. Order-service answers 503 and saves no
order; once the fake has handled every request, the stock must be back to its start value (5). Today it is 4: the
unit is lost, the same as on the VM.

## Evidence (VM, after the run; counters since the containers started, which includes the 20-shopper dry run)
| Evidence | If the explanation below is right | Measured |
|---|---|---|
| catalog `stock_reserve_total{result="reserved"}` (Prometheus) | 10 (dry run) + 74 orders + 28 lost = 112 | **112** |
| order-service log lines `Catalog call failed` | ≈ the 123 503s, all I/O errors (read timeout) | **124**, all `ResourceAccessException: I/O error on POST request` |
| order-service log lines `accepted: PENDING` | 10 + 74 = 84 | **84** |
| catalog log lines `No database connection available` | – | **0**: catalog didn't fail, it was slower than 2 s |
| catalog `stock_reserve_total{result="out_of_stock"}` | – | 35 = 10 (dry run) + 25, while k6 saw 5: 20 "out of stock" answers reached order-service after it had already given up |

So catalog committed **102 reservations for this product, but only 74 orders exist: 28 reservations without an
order**, one unit each.

74 orders vs 72 accepted answers is **not** part of the bug: every 10th shopper resends its request, also after a
503; the key was deleted with the failure, so the resend is a new attempt, and 2 of those got an order (correct). The
script now counts this case (`flash_retry_after_error`).

## Root cause
`OrderService.create` reserves each line at catalog over HTTP (read timeout **2 s**, `order-service`
`application.yml` `catalog.read-timeout`), then saves the order:
1. 200 reserve calls arrive together for the same inventory row. Catalog has 10 DB connections and the conditional
   `UPDATE ... WHERE available >= qty` serializes on the row lock, so requests queue inside catalog.
2. Some calls get their connection late (catalog waits up to 2 s for one) and **commit the reservation** after
   order-service's 2 s read timeout has already fired.
3. Order-service gets `ResourceAccessException`, maps it to `CatalogUnavailableException` (503), and `releaseAll`
   releases only the reservations it got an answer for. The timed-out one is not in the list: never released.
4. Nothing else finds it: the reconciliation job (step 2.6) looks at PENDING **orders** older than 10 minutes; this
   reservation has no order. The saga releases stock only for FAILED orders.

The general rule that was broken: **a timeout is an unknown outcome, not a failure.** The code treated "no answer
in 2 s" as "nothing happened".

Why not simply call `release` after a timeout: release is a relative "add N back" without checking for a prior
reservation (decision 001). If the timed-out reserve never committed, that release would **create** stock, which is
overselling, the worse error.

## Fix (planned in C2, not done)
Continuation step C2 (incident 010, Redis reservation) already plans reservation records with an id, a TTL and
idempotent release. Added to C2 for this incident:
1. Order-service sends a reservation id with every reserve call (e.g. derived from the idempotency key + line).
2. Catalog stores the reservation (id, product, quantity, status). Release is **by reservation id**: releasing an id
   that never reserved, or was already released, changes nothing.
3. On a timeout (or any unknown outcome), order-service releases by that id. Safe whether or not the reserve
   committed.
4. A reservation that is never confirmed by an order expires after its TTL and its stock returns (covers a crash of
   order-service between reserve and save, the gap noted in `OrderService`'s javadoc).
5. Proof: an order-service IT where the fake catalog commits the reservation but answers after the read timeout
   (fails today: units lost), and the same 200-shopper flash run with the invariant check PASS.

Alternative considered: a longer read timeout (e.g. 10 s). It makes the window smaller but keeps the leak, and
holds order-service threads longer during exactly the bursts where they are scarce.

## Before / after
| | Before (2026-12-04, `95ff7ec`) | After (C2) |
|---|---|---|
| Flash sale 200 shoppers, 100 units: accepted / 409 / 503 | 72 / 5 / 123 | |
| Stock check (available + held = 100) | **FAIL: 72** (28 units lost) | |
| Order p95 | 5723 ms | |
