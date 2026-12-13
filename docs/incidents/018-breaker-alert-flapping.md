# Incident 018: the CircuitBreakerOpen alert never fires while the provider stays slow

| | |
|---|---|
| Status | **Reproduced** on the VM (failure drill 3, 2026-12-13) and in a promtool test. Fix: next commit |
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
_(next commit)_

## Before / after
| | Before (rule `== 1`, `for: 1m`) | After |
|---|---|---|
| promtool: breaker open 3 of 4 samples for 2 min | no alert | |
| VM drill 3 (breaker open ~105 s of 125 s) | `pending` only, never `firing` | |
