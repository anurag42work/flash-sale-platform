# Decision 022: failure drills on the live VM (step 5.2)

**Status:** accepted (step 5.2, 2026-12-07) · **Scope:** `scripts/drills/` (lib + 5 drills), `loadtest/baseline.js`
(`ORDER_PRODUCT_ID`), [docs/failure-drills.md](../failure-drills.md), runbook
[section 17](../deploy/oracle-vm.md#17-failure-drills-step-52)

## Problem
Days 1-4 tested failures one at a time in integration tests (Kafka paused in `OutboxIT`, a slow fake provider in
incident 005, a held pool in `PoolSaturationIT`). They didn't show what happens **on the real stack under load**
when a whole dependency goes away: what users see, whether data stays correct, and how long recovery takes.

## Choices
| Choice | Why | Alternative → trade-off |
|---|---|---|
| One script per drill + a shared `lib.sh` (begin, status loop, undo, recovery wait, orders by reason) | Every drill prints the same kind of timeline, so drills can be compared; each script is ~30 lines and readable | One script with a drill argument → fewer files, but one long `case` with five different undo paths |
| **Undo in a `trap` on EXIT/INT/TERM**, safe to run twice | A drill must never leave the live system broken, also on Ctrl+C or an error halfway | Undo as the last line only → an error or Ctrl+C leaves Redis/Kafka stopped |
| Crash = `docker kill` (SIGKILL) + explicit `start` | A real crash: no graceful shutdown, in-flight requests die. Docker's restart policy doesn't restart a container stopped by `docker kill`, so the script starts it | `docker compose restart` → SIGTERM, Spring finishes in-flight requests: tests far less |
| Slow provider = recreate payment-service with `PAYMENT_PROVIDER_LATENCY_MS` from the shell (beats `.env`), then recreate with the normal value | No code change; `.env` is never edited, so nothing can be left behind | An admin endpoint to change latency at runtime → no restart, but code in the service only for drills |
| Load = `baseline.js` at **100 RPS**, 6-minute hold | Passed with room on Day 4 (p95 59-61 ms): errors come from the drill, not from CPU saturation | 200 RPS → closer to capacity, but 74-82 % CPU mixes CPU effects into every drill |
| `-e ORDER_PRODUCT_ID`: every order buys **one drill product** (100 000 units, new per drill) | `verify-invariants.sh` then checks stock conservation exactly, so a lost reservation (incident 015's crash form) shows up. ~10 orders/s on one row don't queue, so the drill itself can't cause the timeout leak | Orders over 10 000 `LOAD-` products → a leak of a few units in 1 000 000 is invisible, and earlier orders + stock resets make the sum meaningless |
| **Recovery** = all containers healthy **and** no outbox row unsent for > 10 s | Under load new outbox rows appear constantly, so "unsent = 0" is rare even when healthy; an old unsent row is what means "stuck" | "Unsent = 0" → may never be true during load. Health only → misses a relay that is healthy but not publishing |
| Status from `psql` every 5 s (outbox, PENDING orders, stuck keys) | Cheap, exact, and reachable without Kafka (Kafka is down in drill 2) | Kafka CLI for lag every 5 s → a JVM start per sample (seconds, memory in the broker container); lag is checked once at the end instead |
| "Expected" written before the runs, "Observed" only from real output | Makes a surprise visible as a surprise; no invented results | Write the doc after the runs → easy to describe what happened as what was intended |

## How it was checked before the VM
- shellcheck clean on `lib.sh` and the 5 drills (one intended `SC2016` disabled with a comment: the variable expands
  inside the container).
- `k6 inspect` on `baseline.js` with and without `ORDER_PRODUCT_ID`, and on `volume.js` (imports it).
- The recovery check's parser tested on a sample status line (healthy: ages 2 and 0) and on "db unreachable" (no
  age → not recovered).
- The drills themselves only run on the VM (no full stack on the laptop): the first one, drill 1, is the gentlest.

## Consequences
- The drills touch the live system: during a drill some users get errors. Fine for a portfolio VM; a real
  production system would run them in a staging copy or with a small blast radius first.
- Drill 4 is expected to show known gaps (incident 015's crash form, IN_PROGRESS keys kept until the 24 h cleanup).
  Those are recorded as findings, not fixed during the drill.
