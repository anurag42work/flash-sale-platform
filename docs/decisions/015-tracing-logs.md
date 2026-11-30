# Decision 015: distributed tracing and correlated JSON logs (Micrometer Tracing + Zipkin)

**Status:** accepted (step 4.2, 2026-11-30) · **Scope:** Micrometer Tracing (Brave) in the 5 services, common-lib
`tracing/`, outbox `trace_headers` (order V6, payment V3), gateway `TraceBaggageFilter`, `deploy/compose.yml` (env),
`deploy/compose.obs.yml` (Zipkin), Grafana Zipkin datasource, CI `obs-check` trace check

## Problem
Metrics (decision 014) say *that* p95 is high or orders fail. They don't say *which* order was slow or *where* the time
went: gateway, catalog reserve, the outbox wait, Kafka, the payment provider. Day 4/5 load tests and incidents 006-009
need that, plus a way from one log line to everything that happened to that order in all 4 services.

## What we built
1. **Tracing** in all 5 services: `micrometer-tracing-bridge-brave` + `zipkin-reporter-brave` (Boot BOM versions),
   W3C `traceparent` over HTTP (Boot's `RestClient.Builder`, Spring Cloud Gateway) and Kafka headers
   (`spring.kafka.template/listener.observation-enabled`). Sampling `TRACING_SAMPLING_PROBABILITY` (default 1.0).
   Export only when `TRACING_EXPORT_ENABLED=true` (compose); the laptop and tests export nothing.
2. **Across the outbox**: `OutboxWriter` stores the current trace (traceparent + baggage) in `outbox.trace_headers`;
   `OutboxRelay` publishes each row inside a span "outbox publish" that continues it (`common-lib OutboxTracing`).
3. **Payment provider span**: the call runs on the bulkhead's thread, so the observation `payment.provider.charge`
   gets the listener's observation as explicit parent. Side effect: a timer `payment_provider_charge_seconds`.
4. **Noise off**: spans of `/actuator/**` are not exported (`SpanExportingPredicate`; the metrics still count them);
   `@Scheduled` observations are off (the relay alone would be 2 traces per second).
5. **The gateway is the edge**: `management.tracing.propagation.consume: []` (a client's trace context is ignored);
   `TraceBaggageFilter` strips every client trace header and writes `baggage: correlationId=<id>,userId=<sub>`.
6. **Logs**: baggage fields → MDC (`correlation.fields`); compose sets `LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs`, so every
   line is JSON with `traceId`, `spanId`, `correlationId`, `userId`. One INFO line per order step (accepted,
   CONFIRMED/FAILED, payment decided with the provider time).
7. **Zipkin** `openzipkin/zipkin-slim:3.6.1` in `compose.obs.yml`, in-memory, newest 50 000 spans, `127.0.0.1:9411`;
   Grafana datasource `zipkin` (Explore).
8. **CI** `obs-check`: after e2e, some trace in Zipkin must contain spans of gateway, order, catalog AND payment.

## Choices
| Choice | Why | Alternative → trade-off |
|---|---|---|
| Brave bridge + Zipkin reporter | The plan's stack; Boot auto-configures both; Zipkin accepts spans directly | OpenTelemetry bridge + OTLP → vendor-neutral standard, but one more piece (collector) or a different backend |
| Store trace headers with the outbox row | The relay runs later on a scheduler thread; without it one order was 2+ traces (proven: OrderTracingIT fails without it) | Trace id in the event payload → no migration, but tracing leaks into the business contract (`EventEnvelope`) |
| Explicit parent for the provider observation | One line, visible where the thread hop happens | Context-propagating executor for the bulkhead → generic, but hidden and more setup |
| Gateway ignores client trace context | A client could force sampling (`-01`) on every request under load, or pick trace ids (test: the client's id reached downstream before the fix) | Trust it → a client's own trace could include ours (we have no such client) |
| Baggage for correlationId/userId, set only by the gateway | Crosses HTTP, Kafka and the outbox, so payment logs carry them too | MDC filter per service from `X-User-Id` → simpler, values stop at the first Kafka hop |
| Gateway writes the `baggage` header itself | Tracer API in a gateway filter hits Spring Security's observation; values never left the gateway (tried) | Context propagation hooks in Reactor → MDC in the gateway's own logs too, much more machinery |
| Strip `baggage`, B3, `traceparent` AND `userId`/`correlationId` headers | Gateways forward client headers; Brave reads each baggage field also as a header of its own (seen in the outbox row) | Strip only `baggage` → `userId: x` from a client would land in our logs |
| ECS JSON, only in compose | A published schema, top-level `traceId`; humans keep text locally and in tests | logstash format → flatter; JSON everywhere → unreadable test output |
| Drop actuator spans with `SpanExportingPredicate` | Health checks + scrapes every few seconds would bury real traces and fill the span cap | `ObservationPredicate` → also removes them from the request metrics |
| Zipkin in-memory, 50 000 spans, heap 192m, mem 448m | Measured (below); fits the remaining Day 4 budget | Default 500 000 spans → ~1 GiB heap; Elasticsearch/Cassandra storage → durable, several GB |
| Traces viewed in Grafana, Zipkin UI via SSH tunnel | Behind the existing Nginx basic auth + Grafana login; no new public surface | Nginx `/zipkin/` → Zipkin's nicer UI, one more thing to protect |
| No Prometheus job for Zipkin | `docker stats` and the deploy health wait cover it | Scrape `/prometheus` → JVM panels for Zipkin, one more target in the up-checks |

## Measured
Laptop: Windows 11, Docker Desktop/WSL2 capped at 3 GB, `zipkin-slim:3.6.1`, `cpus 0.5`, 2026-11-30. Synthetic traces
of 12 spans each across 5 service names, ~10 tags per span (~590 bytes of JSON per span), posted in batches of 1200.
- Heap 256m, cap 100 000 spans: heap used 85 / 146 / 196 / 238 MiB at 24k / 48k / 72k / 96k spans; between 96k and
  120k: `Terminating due to java.lang.OutOfMemoryError: Java heap space` (exit 3). About 2 MiB of heap per 1000 spans.
- Heap 192m, cap 50 000 (chosen): container 202 MiB at start, 263 / 313 / 316 / 319 MiB after 30k / 60k / 90k / 120k
  spans sent (heap 102 / 165 / 165 / 159 MiB: the cap holds). Trace searches: 100 traces of a service 0.21 s and
  0.04 s, 1000 traces (7 MB JSON) 0.55 s; container 320 MiB afterwards, no restart.
- Grafana 13.3.2 with both datasources, first start with a fresh volume: 275 MiB of 384 (decision 014 measured 182-186
  MiB with one datasource). One reading; the VM value decides whether 384m stays.
- Not measured yet: the overhead of tracing on request latency (step 4.3 baseline runs with sampling 1.0 and 0.1).
- VM (Oracle A1, 2 OCPU / 12 GB, 2026-11-30, shortly after the deploy + one e2e order): zipkin 204 MiB of 448, grafana
  230 MiB of 384 (so 384m stays), prometheus 55 MiB; host `used` 3.4 GiB, `available` 8.2 GiB (decision 011 section 6).
- First trace on the VM (the e2e order right after the deploy, cold JVMs): one trace, 16 spans, 4 services, 1.84 s from
  request to CONFIRMED; request 650 ms, `outbox publish` ~0.35 s after it ended. Same 16 spans as the CI trace check.
  Screenshots: [overview](../img/trace-overview.png), [waterfall](../img/trace-waterfall.png).

## Consequences
- The deploy starts Zipkin (`compose_with` already includes `compose.obs.yml`), **but Grafana must be restarted once**
  (seen on the VM): its compose definition didn't change, so the deploy left it running, and Grafana reads datasource
  files only at startup. Same for any later change in `deploy/grafana/provisioning/datasources/` (runbook 14).
  - Alternative: a hash of the provisioning folder as a container label, so compose recreates Grafana when a file
    changes. Automatic, but one more moving part in every deploy for a rare change.
- Traces are lost when Zipkin restarts (deploy of a new Zipkin version, OOM). Metrics and logs are not.
- Under load: set `TRACING_SAMPLING_PROBABILITY=0.1` in `/opt/flashsale/.env` and redeploy, or the cap holds only the
  last minutes. The trace id is in every log line either way; only sampled traces are in Zipkin.
- A new service must keep the gateway as the only setter of the baggage (it is read, never set, in the services).
