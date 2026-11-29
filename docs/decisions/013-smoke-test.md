# Decision 013: k6 smoke test of the live system

**Status:** accepted (step 3.3, 2026-11-29) · **Scope:** `loadtest/smoke.js`

## Problem
After a deploy we know the containers are healthy (`deploy.sh`) and `/actuator/health` answers through Nginx (the CI
smoke step). That doesn't prove a *user* can do anything: register, log in, buy. We need one quick, repeatable
check of the real flow against the real URL, runnable from any machine with k6.

## What it does
1 virtual user, 1 iteration, `BASE_URL` from the environment:
1. register `smoke-<uuid>@example.com` → 201
2. login → 200 + `accessToken`
3. find a product with stock
4. order quantity 1 with an `Idempotency-Key` → 202 PENDING; the **same request again** → 202, same order id,
   `Idempotent-Replayed: true`
5. poll `GET /api/orders/{id}` (1 s, max 30 s) until CONFIRMED or FAILED

Pass = every check holds (`checks: rate==1.0`) and no request failed (`http_req_failed: rate==0`). Otherwise k6
exits with code 99, so a pipeline step can use it later.

## Choices
| Choice | Why | Alternative → trade-off |
|---|---|---|
| Use an existing product with stock (newest 20, first with `available >= 1`) | A smoke test should only need what a normal user can do. Creating a product needs an admin account, i.e. an admin password on the laptop or in CI | Create a product as admin → independent of the data, but needs a privileged secret and leaves a product per run |
| CONFIRMED **and** FAILED both pass | The mock provider declines ~10 % on purpose. FAILED + stock released is the saga working, not a failure. Only "still PENDING after 30 s" means the flow is broken | Only CONFIRMED passes → ~10 % false alarms |
| Retry the same order with the same key | One extra request checks the duplicate-order protection (incident 002) on the live system, not only in tests | Skip it → simpler, but the most important correctness feature goes unchecked after a deploy |
| No latency threshold | There is no measured baseline yet. A made-up number either never fires or fires for no reason (CLAUDE.md: never invent performance numbers) | `p(95)<500` now → looks complete, but it means nothing. Day 4 sets one from measured data |
| `name` tag per request (`GET /api/orders/{id}`) | Polling would otherwise create one metric series per order URL | Untagged → messy summary, and high cardinality once results go to Prometheus (Day 4) |
| `fail()` with status + body | A failed run says *what* broke (`register: expected HTTP 201, got 0`), not just "check failed" | Plain `check` → keeps going and reports a list of red checks without the response |
| Run from the laptop (for now) | Tests the real path users take: DNS, TLS, Nginx, from outside Oracle's network | In the deploy job (needs one more action or a k6 install in CI → not added without asking) |

## Side effects (accepted)
Each run leaves 1 user and 1 order on the target. A CONFIRMED order takes 1 item of stock, and a FAILED one gives
it back. When the e2e product runs out, `scripts/vm/e2e-flow.sh` on the VM creates a new one (10 in stock).
Login is limited to 5 per minute per IP: a run uses 1.

## Measured (2026-11-29)
From the laptop (Windows, home internet in India) against `https://<domain>` (Oracle A1 VM, commit `0abc11b`):
- **PASSED:** 13/13 checks, 7 requests, 0 failed, iteration 4.47 s.
- Order CONFIRMED after ~1.3 s of polling. Product 3 (`E2E-1795944713`) had 10 available.
- `http_req_duration` med 270 ms, max 890 ms. That's over the internet from home and includes the TLS handshakes,
  so it's not a server latency figure.

Negative check: `BASE_URL=http://127.0.0.1:9` → `register: expected HTTP 201, got 0`, exit code 99.
