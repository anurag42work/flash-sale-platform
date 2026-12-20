# Incident 019: idempotency keys stuck IN_PROGRESS

| | |
|---|---|
| Status | **Seen on the VM (2026-12-13, 2026-12-19), tests written, fix in progress** (branch `incident/019-stuck-idempotency-keys`) |
| Service | order-service (`IdempotencyService`, `OrderService.create`) |
| Found by | failure drill 4 and the flash sale, checked by `scripts/vm/verify-invariants.sh` |
| Known since | [decision 002](../decisions/002-idempotency.md), "Not solved here" |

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
