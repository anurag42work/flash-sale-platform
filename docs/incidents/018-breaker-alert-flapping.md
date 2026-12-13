# Incident 018: the CircuitBreakerOpen alert never fires while the provider stays slow

| | |
|---|---|
| Status | **Fixed and proven on the VM** (drill 3 rerun 2026-12-13, `60edf59`: alert **firing** 102 s into the slow window) |
| Service | Prometheus alert rule `CircuitBreakerOpen` (`deploy/prometheus/rules/alerts.yml`), payment-service breaker `paymentProvider` |
| Found by | Failure drill 3 (step 5.2), [docs/failure-drills.md](../failure-drills.md) |
| Branch | `incident/018-breaker-alert-flapping` |
| Related | incident 005 / decision 006 (the breaker), decision 014 (metrics and alerts) |

## Symptom
Drill 3 made the payment provider slow (5 s per call) for 125 s at 100 RPS. The circuit breaker did its job: it was
OPEN about **105 s of the 125 s**, and 1570 orders failed fast with `PAYMENT_PROVIDER_UNAVAILABLE`. But the alert
`CircuitBreakerOpen` reached only **`pending`, never `firing`** (`max_over_time(ALERTS{alertname="CircuitBreakerOpen"}[1h])`).
Nobody would have been paged during a two-minute provider outage that failed every order.

## How it was reproduced
1. VM: runbook section 17, drill 3 (`scripts/drills/03-payment-slow.sh`) under `baseline.js` at 100 RPS.
2. Test: `deploy/prometheus/tests/alerts-test.yml`, case "CircuitBreakerOpen while the provider stays slow": the
   `state="open"` gauge scraped every 15 s, open in 3 of every 4 samples for 2 minutes. With the rule as it was, the
   test fails: expected the alert at minute 3, got none.
   ```
   docker run --rm -v "$PWD/deploy/prometheus:/etc/prometheus:ro" --entrypoint promtool \
     prom/prometheus:v3.16.0 test rules /etc/prometheus/tests/alerts-test.yml
   ```

## Root cause
The rule was `resilience4j_circuitbreaker_state{state="open"} == 1` with `for: 1m`: the condition must be true at
**every** evaluation for one minute. A breaker that stays open does not stay in state OPEN: after
`waitDurationInOpenState` (10 s) it goes HALF_OPEN for a few test calls, they fail (the provider is still slow), and
it opens again. Whenever a scrape (every 15 s) lands in HALF_OPEN, the open gauge is 0, the condition is false, and
the `for` timer starts again from zero. With a probe every 10 s and a scrape every 15 s, the condition never held
for a full minute.

## Fix
Alert on how much of the time the breaker was open, not on one unbroken stretch:
```yaml
expr: avg_over_time(resilience4j_circuitbreaker_state{state="open"}[2m]) > 0.5
for: 30s
```
`avg_over_time` of a 0/1 gauge is the share of samples in which the breaker was open. A HALF_OPEN sample lowers the
average a little instead of resetting a timer.

Why these numbers (worked out on drill 3, open ~84 % of the time): the 2-minute average passes 0.5 after about 71 s,
`for: 30s` then fires at about **100 s**, inside the 125 s outage. With `for: 1m` it would have fired at about 131 s,
after the drill had already ended. A single short open period (30 s = 2 samples of 8, average 0.25) does not fire;
the test pins that too.

**Alternative:** alert on the rate of calls the breaker refused (`resilience4j_circuitbreaker_not_permitted_calls`).
It shows the user impact directly, but needs traffic: an open breaker on a quiet system would not alert. The share
of time open works with or without traffic.

**Trade-off:** the alert now fires about 100 s after the provider fails instead of the 1 minute the old rule
promised (and never delivered). A shorter window (1 m) would be faster but, with only 4 samples, one or two
half-open samples decide whether it is above 0.5.

## Before / after
| | Before (rule `== 1`, `for: 1m`) | After (`avg_over_time[2m] > 0.5`, `for: 30s`) |
|---|---|---|
| promtool: breaker open 3 of 4 samples for 2 min | no alert (test FAILED) | **firing** at minute 3 (test passes) |
| promtool: one 30 s open period | no alert | no alert |
| VM drill 3 (provider 5 s for ~125 s, 100 RPS) | `pending` only, never `firing` (breaker open ~105 s of 125 s) | **`firing`**, first at **15:01:36Z = 102 s** after the slow window started (14:59:54Z; predicted ~100 s), 22 s before it ended; breaker open ~90 s of ~124 s (15 s samples, ±15 s) |

**VM proof (2026-12-13, `60edf59`, drill product 430015):**
`max_over_time(ALERTS{alertname="CircuitBreakerOpen"}[30m])` returned `alertstate="firing"`; the first firing time
from `min_over_time(timestamp(ALERTS{...,alertstate="firing"})[2h:15s])`, the open time from
`sum_over_time(resilience4j_circuitbreaker_state{state="open"}[2h:15s]) * 15`. Users saw nothing (k6 0.00 % errors,
p95 181 ms); 1497 orders failed fast with `PAYMENT_PROVIDER_UNAVAILABLE`; stock conserved, DLT 0.

**Found on the way: a deploy doesn't load new alert rules.** Prometheus reads `deploy/prometheus/` from the
checkout on the VM but only at start; `deploy.sh` recreates the app containers, not Prometheus (it had been up
13 days). Before the rerun the rule was loaded by hand with `dc kill -s HUP prometheus` and checked in
`/api/v1/rules`. Without that the drill would have tested the old rule. → todo.
