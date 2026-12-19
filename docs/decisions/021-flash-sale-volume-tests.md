# Decision 021: flash-sale test, volume test and invariant check (step 5.1)

**Status:** accepted (step 5.1, 2026-12-04) · **Scope:** `loadtest/flash-sale.js`, `loadtest/volume.js`,
`scripts/vm/flash-sale-seed.sh`, `scripts/verify-invariants.sql`, `scripts/vm/verify-invariants.sh`, runbook
[section 16](../deploy/oracle-vm.md#16-flash-sale-and-volume-tests-step-51)

## Problem
Day 1 proved "no overselling" and "no duplicate orders" with integration tests (incidents 001 and 002), in one JVM
against Testcontainers. Day 4 measured throughput, but with 1 000 000 units per product, so stock never ran out.
Missing: the same guarantees **on the live system under a real burst**: many shoppers, one product, little stock,
client retries. And a run long enough (100 000+ requests) to show the sustainable rate holds and leaves no stuck
events behind.

## Choices
| Choice | Why | Alternative → trade-off |
|---|---|---|
| **One VU = one shopper**, executor `per-vu-iterations` with 1 iteration | Each shopper has its own user and token, so the gateway's per-user order limit (2/s, burst 5) applies as for real people, and "one order per user" can be checked in the DB | `shared-iterations` with fewer VUs → fewer connections from the laptop, but a VU would send orders for several users one after another: no burst |
| **Barrier = common start time** from `setup()` (sign-up time + 30 s); each VU sleeps until then | Simple, all VUs live in one k6 process with one clock. The spread of the actual send times is measured (`flash_send_offset`), so "at the same moment" is a number, not a claim | k6 has no built-in barrier; a counter in Redis/HTTP polling → extra moving parts, and still not exact |
| **Sign-up spread out** (`SIGNUP_RATE`, default 10 users/s) inside the VUs, not in `setup()` | Register + login are BCrypt on 2 OCPUs and limited per IP (raised limits: 50/s); all at once would measure the sign-up, not the sale. `setup()` data is copied into every VU: 5000 tokens there = 5000 copies of the list in laptop memory | Register all users in `setup()` (as `baseline.js` does) → fine for 200 users, too slow and memory-heavy for thousands; access tokens also live only 15 min |
| A VU that reaches the barrier late **counts as a failure** (`flash_late`) | A late VU means the sign-up was slower than planned: the burst was smaller than it looks. The run must be repeated with a lower `SIGNUP_RATE` | Let late VUs order anyway and ignore them → the run "passes" with a weaker burst |
| **Duplicates: every 10th VU resends the same request after the reply** (sequential, user's choice) | Tests the replay path a real client hits after a timeout or lost reply: same key → same order, `Idempotent-Replayed: true` | Concurrent duplicates (`http.batch`) → also hit `409 in progress`, but the outcome depends on timing, so the pass/fail rule would be fuzzy |
| **New product per run** (`FLASH-<UTC time>`, `flash-sale-seed.sh`) | The invariant check compares stock with orders for the product; orders from an earlier run would break that sum | Reset one product's stock each run → the old orders still point at it |
| **Pass/fail in k6 thresholds**: accepted ≤ stock, 0 unexpected answers, 0 replay mismatches, 0 failed sign-ups, 0 late VUs | k6 exits non-zero on a failed run, as in Day 4 | Read the counts by hand → easy to miss one |
| **Invariants in SQL + Kafka, after the run** (`verify-invariants.sh`) | What k6 sees is the client side; overselling or a lost release is only visible in the databases: `available + units held by non-FAILED orders = start stock` (since incident 015's fix also + units reserved without an order, which return when they expire), confirmed ≤ stock, no user with two orders, no stuck idempotency keys, no outbox rows unsent > 1 min, consumer lag 0, DLT counts before/after | Check only the catalog stock → misses a lost stock release (saga) and duplicate orders |
| No check for duplicate `(user_id, idem_key)` rows | The primary key of `idempotency_keys` makes them impossible; counting them proves nothing. "A user with two orders for the flash product" is the duplicate that could really happen | Count them anyway (the plan's wording) → always 0 |
| One database at a time (`\connect` + `\gset`), compared at the end | One database per service, no cross-database joins (design rule) | `dblink`/`postgres_fdw` → one query, but an extension installed only for a check |
| `volume.js` **imports** `setup()` and the request mix from `baseline.js` | Same users, products and requests as the Day 4 rows, so 10 minutes at 200 RPS is comparable with the 5-minute runs | Copy the code → two versions drift apart |
| Volume: `constant-arrival-rate` 200 RPS × 10 min (~120 000 planned requests), pass at ≥ 100 000 | 200 RPS passed twice on Day 4 (p95 112-116 ms, 81-82 % CPU); 300 failed. 10 min leaves a 20 % margin over 100 000 | Ramp like `baseline.js` → closer to Day 4, but the plan asks for a constant rate; a warm-up run before covers the cold-JVM effect |

## How it was checked before the VM
- `k6 inspect`: both scripts parse; options resolved as intended (per-vu-iterations 1000 × 1, maxDuration = sign-up +
  3 min; constant-arrival-rate 200/s for 10 min).
- shellcheck: `flash-sale-seed.sh` and `verify-invariants.sh` clean.
- `verify-invariants.sql` in a throwaway `postgres:16.16-alpine` with the real Flyway migrations of catalog, order and
  payment: correct data → 7 of 7 PASS (newest FLASH- product picked, an order for an older one not counted as a
  duplicate, a fresh IN_PROGRESS key and a fresh unsent outbox row allowed); broken data → the 6 breakable checks FAIL
  (`available < 0` is blocked by the V2 CHECK); unknown SKU → psql stops (exit 3, "no rows returned for \gset").
- The k6 logic itself was not run before the VM (no local stack, no stub). The first VM runs are small on purpose
  (20, then 200 users): they are the dry run.

## Consequences
- The flash-sale VU count is limited by the laptop (8 GB): the highest count that ran cleanly is recorded, not 5000
  by default.
- Every k6 VU keeps its own connection; 1000+ shoppers = 1000+ TLS connections to Nginx at the same moment. Ubuntu's
  default `worker_connections` is 768 per worker; if Nginx runs out, that is a finding to record (Nginx error log:
  "worker_connections are not enough"), not something changed before the test.
- The order is accepted with 202 and decided later by the payment saga; the mock provider declines some payments, so
  "confirmed" ≤ "accepted" ≤ stock. The stock sum check is valid only after the queues are drained (≥ 1 min after).
