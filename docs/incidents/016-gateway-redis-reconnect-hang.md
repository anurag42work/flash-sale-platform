# Incident 016: gateway requests hang ~20 s after a Redis restart

| | |
|---|---|
| Status | **Reproduced twice on the VM (2026-12-12, 2026-12-13), root cause narrowed, not fixed.** Next: a gateway IT that stops and starts Redis under requests, then the fix (planned with the user first) |
| Service | gateway-service (Spring Cloud Gateway `RequestRateLimiter` → `RedisRateLimiter`, Lettuce Redis client), Nginx in front |
| Found by | Failure drill 1 (`scripts/drills/01-redis-stop.sh`, step 5.2), [docs/failure-drills.md](../failure-drills.md) |
| Branch | found on `test/drill-results` (recorded only; no code change) |
| Decision | 008 (rate limiting, "fail open") holds while Redis is down, not after it comes back |

## Symptom
Drill 1, run 2 (2026-12-13, `cb2a57b`): `baseline.js` at 100 RPS (orders to drill product 420011), Redis stopped
05:36:24-05:37:25 UTC (`docker compose stop redis`), healthy again at 05:37:32.
- **While Redis was down, users noticed little**: the limiter failed open (below).
- **After Redis was back**, requests hung: Nginx logged **1074 × 504** (its `proxy_read_timeout` is 20 s) for requests
  that started ~05:37:1x-05:38:0x UTC. In those 10-second slots almost every request was a 504, and only 128-272
  requests per 10 s reached Nginx at all (normal at 100 RPS: 1000), because all 400 k6 VUs were stuck waiting.
- k6: 4.66 % errors, p99 20 078 ms (every request type), 82.6 of 100 RPS, 6274 dropped iterations. (A short network
  drop on the laptop added a few `unreachable network` errors; the 504s are server-side, in Nginx's log.)
- Run 1 (2026-12-12) showed the same: 1081 × 504 for requests started ~11:05:40-11:06:40 UTC, after Redis was back at
  11:05:52.
- Data stayed correct in both runs (stock conserved, outbox drained, lag 0, DLT 0).

## Timeline, run 2 (UTC; Nginx logs in IST and when a request ends)
| Time | Gateway Redis client (`ConnectionWatchdog`, rate limiter) | Nginx, requests per 10 s |
|---|---|---|
| 05:36:24 | Redis stopped. Reconnect attempts at :24, :30, :42, :59, all `Failed to resolve 'redis'` (Docker's DNS has no `redis` while the container is stopped) | ~1000 (normal) |
| 05:36:25-05:37:24 | ~100 `Redis command timed out` + `Error calling rate limiter lua` per second = every request waits 500 ms, then passes (fail open) | ~1000 |
| 05:37:25 | Redis started, healthy 05:37:32 | |
| 05:37:00-05:38:20 | **no reconnect attempt for 82 s** (05:36:59 → 05:38:21); rate-limiter timeouts fall to a few per second, then nearly 0 | 602, 662, 301, then 128 / 272 alternating; **504s logged 05:37:3x-05:38:2x** |
| 05:38:21 | reconnect attempt; fails at 05:38:26: `Connection initialization timed out after 500 millisecond(s)` | |
| 05:38:28-05:38:56 | 2548 × `Redis command timed out` (fail open again, 500 ms each) | 358, 599 |
| 05:38:56 | `Reconnected to redis` | back to ~1000 |

## What is known
- **Fail open works while Redis is down**: each rate-limit call waits its 500 ms command timeout
  (`spring.data.redis.timeout`), logs an error, and lets the request through.
- **After Redis is back, the gateway's client stays disconnected for ~90 s** (reconnected 91 s after Redis was
  healthy): there was no reconnect attempt between 05:36:59 and 05:38:21.
- **During that gap, requests hang instead of timing out**: hundreds of 504s, while the gateway logged only a few
  rate-limiter timeouts. The calls did not reach the 500 ms timeout path.
- **Nothing in the gateway bounds the hang**: the route's `response-timeout: 15s` covers the call to the downstream
  service; the rate-limiter filter runs before it. Only Nginx's 20 s ended these requests.

## Not proven yet (to test in the IT, not assumed)
- Why there was no reconnect attempt for 82 s (the client's reconnect delay grows between failed attempts; whether
  that explains 82 s is not checked).
- Why calls made while the client was disconnected did not time out after 500 ms (the client queues commands while
  disconnected by default; whether those queued commands are covered by the command timeout is not checked).

## How to reproduce
- VM: runbook section 17, drill 1 (both runs above).
- Locally (planned, the failing test): a gateway IT with a Testcontainers Redis that is stopped and started again
  while requests run, measuring each request's time. Expected today: requests far above 500 ms after the restart.

## Fix (not done; options to plan with the user)
1. **A hard timeout around the rate-limiter call** in the gateway (Reactor `timeout`, then fail open): bounds every
   request whatever the Redis client does. Our own code, easy to test.
2. **Redis client options**: reject commands while disconnected instead of queueing them, and a shorter reconnect
   delay: fixes it at the source, but depends on library behaviour the IT has to prove first.
Proof for either: the IT green, then drill 1 again with 0 × 504 after the restart.

## Before / after
| | Before (2026-12-13, `cb2a57b`) | After |
|---|---|---|
| Drill 1, 100 RPS: 504s after the Redis restart | 1074 (run 1: 1081) | |
| k6 errors / p99 | 4.66 % / 20 078 ms (run 1: 3.26 % / 20 035 ms) | |
| Gateway reconnected after Redis was healthy | 91 s | |
