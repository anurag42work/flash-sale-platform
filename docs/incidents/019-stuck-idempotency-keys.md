# Incident 019: idempotency keys stuck IN_PROGRESS

| | |
|---|---|
| Status | **Fixed, proven in tests and on the VM (2026-12-20)** (PR #56) |
| Service | order-service (`IdempotencyService`, `OrderService.create`) |
| Found by | failure drill 4 and the flash sale, checked by `scripts/vm/verify-invariants.sh` |
| Decision | [002, section 7](../decisions/002-idempotency.md) (until this fix listed there as "not solved here") |

## Symptom
`verify-invariants.sh`: "order: idempotency keys IN_PROGRESS > 1 min" FAILs.

| When | Event | Keys stuck |
|---|---|---|
| 2026-12-13 | Drill 4: order-service killed under 100 RPS | 2, both created in the second of the kill |
| 2026-12-19, 04:00Z | Flash sale, 200 shoppers, no crash | 4 |
| 2026-12-19, 16:06Z | Drill 4 | 1 more (4 → 5) |

A retry with a stuck key gets 409 "still in progress" until the hourly cleanup removes keys older than 24 hours. The
buyer can't finish this purchase with that key, and never learns whether the order exists.

## Root cause
Creating an order takes three separate database steps: claim the key (commit), save the order + outbox row (commit),
mark the key COMPLETED (commit). A failed order deletes its key instead. Nothing repairs the key when the process dies
in between, or when the last step gets no database connection:

| It stops | Left behind | A retry gets |
|---|---|---|
| before the order is saved | key IN_PROGRESS, no order | 409, although nothing is running |
| after the order is saved, before COMPLETED | key IN_PROGRESS **and an order** | 409, although the order exists |

From the key alone the two cases look the same. So "let a retry take over old keys" would be wrong by itself: in the
second case it creates a **second order**.

The 4 keys without a crash: their cause was not traced. The known way is a busy connection pool (incident 008).

## How it was reproduced
Two tests in `IdempotencyIT`. A trigger makes Postgres refuse the last write on the key for one user:
- `abandonedKeyCanBeRetried`: the order fails and its key can't be deleted. Five minutes later the retry must work.
- `orderIsNotSavedWithoutItsStoredResponse`: the key can't be marked COMPLETED. No order may stay behind, and the
  retry must create exactly one.

Before the fix (laptop, 2026-12-20), both fail:

| Test | Expected | Measured |
|---|---|---|
| Retry with a key abandoned for 5 minutes | 202 | **409**, 0 orders |
| Key can't be completed: orders left behind / stock (start 10, quantity 2) | 0 / 10 | **1 / 8** (the client got a 500) |
| ... then a retry with the same key | 202 | **409**, although the order exists |

## Fix ([decision 002, section 7](../decisions/002-idempotency.md))
1. **Saved together:** the key is marked COMPLETED in the same transaction as the order and its outbox row. So a key that
   is IN_PROGRESS never has an order, and running the request again is safe.
2. **Takeover:** a retry with the same body may take over a key that is IN_PROGRESS for more than 1 minute
   (`idempotency.abandoned-after`).
3. **Owner:** the key row carries the order id of the request that claimed it (`V8`); a takeover writes a new one. A
   first request that was only slow finds another order id when it wants to save: its order is rolled back, its stock
   released, and it answers 409.
4. A failed request deletes only its own unfinished key. If that delete fails too, it's logged and the client still gets
   the real error.
5. Keys from before `V8` have no order id and are never taken over: they may already have an order. The 24 h cleanup
   removes them.

`verify-invariants.sql`: an abandoned key is no longer a failure, only information. The check is now "IN_PROGRESS although
the order exists" = 0.

## Before / after (tests, laptop, 2026-12-20)
| | Before | After |
|---|---|---|
| Retry with a key abandoned for 5 minutes | **409**, 0 orders | 202, 1 order |
| Key can't be completed: orders left / stock (start 10, quantity 2) | **1 / 8** | 0 / 10 |
| ... then a retry with the same key | **409** | 202, 1 order |

New guards: a slow first request whose key was taken over (1 order, its stock back), 20 retries at once on one abandoned
key (1 order, stock taken once), a key from before `V8` (409, no order).

## On the VM (2026-12-20, `d9742b0`)
**Drill 4** (order-service killed 06:58:10Z under 100 RPS, product 450039): "IN_PROGRESS although the order exists" = **0**,
all 8 checks PASS, stock 96 807 + 3 193 = 100 000. Abandoned keys 1 before and 1 after: this kill left no new one, so the
drill alone does not show the takeover.

**Takeover**, checked separately through the gateway with a test user. The abandoned key was **made by hand**: a copy of the
user's completed key (same request hash), set to IN_PROGRESS and 5 minutes old.

| Request | Answer |
|---|---|
| Retry with the abandoned key | **202**, order `1c80aeb8`; log: "Took over an idempotency key that was IN_PROGRESS for more than PT1M" |
| The same request again | **202**, the same order `1c80aeb8` |
