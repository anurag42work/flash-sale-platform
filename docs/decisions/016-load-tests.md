# Decision 016: how load tests are run (baseline, step 4.3)

**Status:** accepted (step 4.3, 2026-11-30) · **Scope:** `loadtest/baseline.js`, `scripts/vm/loadtest-seed.sh`,
gateway `RATE_LIMIT_*` env, `docs/performance.md`, runbook section 15

## Problem
Day 4 needs a measured baseline (and later before/after numbers for incidents 006-009), on a free 2-core VM, driven
from an 8 GB laptop over a home connection. Three things would have made the numbers meaningless:
1. **Rate limits.** All k6 traffic comes from one IP. Login is limited to 5 per minute per IP, anonymous product reads
   to 20/s per IP: a 100 RPS test would mostly measure the limiter (429s).
2. **No data.** The VM had a few e2e products with 10 units each: orders would fail with 409 after seconds, and a
   product list of 5 rows says nothing about list performance.
3. **The load generator itself.** A laptop that can't keep up produces "slow" numbers that belong to the laptop.

## Choices
| Choice | Why | Alternative → trade-off |
|---|---|---|
| Rate-limit values from env (`RATE_LIMIT_<ROUTE>_*`), defaults = production; only login/register raised in `.env` for the test window | The limiter stays in every request's path (its Redis call is part of the measurement); one place to switch, tested (RateLimitConfigTest) | An allow-list for the k6 client IP → login stays protected for everyone else, but a bypass in security code that can be left behind |
| Every k6 request carries a user's JWT | The limits count per user, as for logged-in shoppers; 200 users stay far below the per-user limits even at 400 RPS | Anonymous product reads → per-IP limit of 20/s, would need raising too |
| New users every run (random password) | No state or password shared between runs; nothing secret in git | Fixed users → faster setup, but a password in the repo or in every command line |
| Seed with SQL on the VM (`loadtest-seed.sh`, `LOAD-` SKUs, 1 000 000 units, safe to re-run) | 10 000 products in ~2 s; the stock is reset before each run, so runs are comparable | Create through the admin API → realistic path, but needs the admin password on the laptop and 10 000 calls |
| Open model: `ramping-arrival-rate`, ramp 1 min, hold 5 min | New requests arrive at the target rate whether or not the system keeps up, like real users; a slow system shows as latency and dropped iterations | Closed model (fixed VUs in a loop) → a slow system automatically gets fewer requests and looks better than it is |
| Thresholds per request type (`name` tag), setup excluded (`scenario:baseline`) | 10 % orders can't hide behind 80 % fast reads; registration/BCrypt in setup isn't part of the baseline | One global p95 → simpler, hides the slowest endpoint |
| Achieved RPS counted in the hold phase only | The ramp and setup would drag the average down | k6's `http_reqs` rate → includes setup and ramp |
| Results JSON committed in `loadtest/results/` | Every row in `performance.md` has its raw data next to it | Only the table → numbers can't be checked later |
| Trace sampling 0.1 during runs | Zipkin keeps the newest 50 000 spans; at 1.0 that is under a minute of load | 1.0 → every request traced, the oldest gone before you look |

## Verified before the first real run (laptop, 2026-11-30)
- `k6 inspect`: ramp 1 min to `RPS`, hold 5 min, VUs `max(20, RPS)` .. 400.
- Dry run against a fake API (Python stub in a container, not the real services): 30 users set up, 20.0 of 20 RPS
  achieved, 0 dropped, mix 426 / 43 / 41 requests (random per request, target 80 / 10 / 10), every order with a token
  and an `Idempotency-Key`. Stub stopped mid-run: errors 17.6 %, the summary lists the failed thresholds, k6 exit 99.
  These dry-run numbers say nothing about the system and are not in `performance.md`.
- Seed script against the compose Postgres with catalog's Flyway schema: 10 000 products in 1.7 s, re-run adds none,
  stock set back to 1 000 000, bad input refused.

## Consequences
- During the window login is limited at 50/s per IP for **every** client (weaker brute-force protection): keep the
  window short and remove the lines right after (runbook 15, `docs/todo.md`).
- The VM's database grows with every run (200 users, ~10 % of requests as orders). That is fine for incidents 006/007,
  which need volume; note it when comparing runs far apart.
- The numbers include the internet path laptop → VM and TLS; they are the system as a user sees it, not the services
  alone.
